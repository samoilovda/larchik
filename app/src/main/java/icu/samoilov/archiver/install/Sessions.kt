package icu.samoilov.archiver.install

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller.*
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun Context.installed(pkg: String) = try {
    packageManager.getPackageInfo(pkg, 0)
} catch (_: PackageManager.NameNotFoundException) { null } catch (_: SecurityException) { null }

/**
 * @property source the file it came from
 * @property extras whether the OBB files of a game got to their place, null before that
 * @property asked the confirmation has been shown. It is kept: coming back by the icon on the home screen closes it unanswered.
 */
internal data class Receipt(
    val id: Int, val action: String, val pkg: String, val code: Long, val previous: Long, val obb: String,
    val started: Long, val confirmation: Intent? = null, val asked: Boolean = false, val finished: Boolean = false,
    val problem: Problem? = null, val detail: String? = null, val source: String = "", val extras: Boolean? = null,
) {
    val waitsForExtras get() = finished && problem == null && obb.isNotEmpty() && extras == null
}

/** The receiver may be the first component Android recreates, also when updating Larchik itself. */
internal object Sessions {
    var current by mutableStateOf<Receipt?>(null)
        private set

    private fun prefs(context: Context) = context.getSharedPreferences("installation", Context.MODE_PRIVATE)

    private fun restore(context: Context): Receipt? {
        current?.let { return it }
        val p = prefs(context)
        val id = p.getInt("session", -1)
        if (id <= 0) return null
        val intent = p.getString("confirmation", null)?.let { runCatching { Intent.parseUri(it, Intent.URI_INTENT_SCHEME) }.getOrNull() }
        return Receipt(id, p.getString("action", null).orEmpty(), p.getString("package", null).orEmpty(),
            p.getLong("code", -1), p.getLong("previous", -1), p.getString("obb", null).orEmpty(), p.getLong("started", 0),
            intent, p.getBoolean("asked", false), p.getBoolean("finished", false), p.getString("problem", null)?.let { name -> Problem.entries.find { it.name == name } ?: Problem.Failed }, p.getString("detail", null),
            p.getString("source", null).orEmpty(), p.getString("extras", null)?.toBoolean()
        ).also { current = it }
    }

    private fun save(context: Context, receipt: Receipt?): Boolean {
        val edit = prefs(context).edit().clear()
        if (receipt != null) with(receipt) {
            edit.putInt("session", id).putString("action", action).putString("package", pkg).putLong("code", code)
                .putLong("previous", previous).putString("obb", obb).putLong("started", started)
                .putString("confirmation", confirmation?.toUri(Intent.URI_INTENT_SCHEME))
                .putBoolean("asked", asked).putBoolean("finished", finished).putString("problem", problem?.name).putString("detail", detail)
                .putString("source", source).putString("extras", extras?.toString())
        }
        current = receipt
        return edit.commit()
    }

    fun start(context: Context) {
        val record = restore(context)
        val installer = context.packageManager.packageInstaller
        runCatching { installer.mySessions }.getOrNull()?.forEach {
            if (it.sessionId != record?.id || record.finished || !it.isSealed) abandon(context, it.sessionId)
        }
    }

    private fun abandon(context: Context, id: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(id) }
    }

    fun extras(context: Context, record: Receipt, copied: Boolean) { if (current === record) save(context, record.copy(extras = copied)) }

    fun dismiss(context: Context) { if (current?.finished == true) save(context, null) }

    fun finish(context: Context, record: Receipt, problem: Problem?, message: String? = null) {
        if (current !== record || record.finished && record.problem != Problem.Interrupted) return
        if (problem != null) abandon(context, record.id)
        save(context, record.copy(confirmation = null, finished = true, problem = problem, detail = message?.take(2048)))
    }

    fun receive(context: Context, intent: Intent) {
        val record = restore(context) ?: return
        val id = runCatching { intent.getIntExtra(EXTRA_SESSION_ID, -1) }.getOrNull() ?: return
        if (intent.action != record.action || !acceptsSession(record.id, id)) return
        try { accept(context, record, intent) }
        catch (e: RuntimeException) { finish(context, record, Problem.Failed, e.message) }
    }

    private fun accept(context: Context, record: Receipt, intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        if (pkg != null && pkg != record.pkg) return
        val status = intent.getIntExtra(EXTRA_STATUS, Int.MIN_VALUE)
        if (status == STATUS_PENDING_USER_ACTION) {
            if (record.finished) return
            val next = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
            if (next == null || next.getIntExtra(EXTRA_SESSION_ID, record.id) != record.id) {
                finish(context, record, Problem.Failed)
            } else {
                val pending = record.copy(confirmation = next, asked = false)
                if (!save(context, pending)) finish(context, pending, Problem.Failed)
            }
            return
        }
        if (status == STATUS_SUCCESS) { finish(context, record, null); return }
        if (status < 0) return
        val fallback = when (status) {
            STATUS_FAILURE_ABORTED -> Problem.Cancelled
            STATUS_FAILURE_BLOCKED -> Problem.Blocked
            STATUS_FAILURE_STORAGE -> Problem.Space
            STATUS_FAILURE_INVALID -> Problem.Damaged
            else -> Problem.Failed
        }
        val message = intent.getStringExtra(EXTRA_STATUS_MESSAGE)
        finish(context, record, failure(message.orEmpty(), fallback), message)
    }

    fun confirm(activity: Activity, record: Receipt) {
        if (current !== record || activity.isFinishing || activity.isDestroyed) return
        val intent = record.confirmation ?: return
        try {
            activity.startActivity(intent)
            if (!record.asked) save(activity, record.copy(asked = true))
        } catch (e: Exception) { finish(activity, record, Problem.Blocked, e.message) }
    }

    /** A killed installer can miss its own replacement. Give the final broadcast time to arrive first. */
    fun reconcile(context: Context, record: Receipt) {
        if (current !== record || record.finished) return
        val gone = runCatching { context.packageManager.packageInstaller.getSessionInfo(record.id) == null }.getOrDefault(false)
        if (!gone && System.currentTimeMillis() - record.started < 30 * 60_000) return
        val now = context.installed(record.pkg)
        val updated = now != null && now.longVersionCode == record.code && now.lastUpdateTime > record.previous &&
            now.lastUpdateTime >= record.started
        finish(context, record, if (updated) null else Problem.Interrupted)
    }

    suspend fun install(context: Context, file: PackageFile, progress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        if (file.size > context.filesDir.usableSpace) invalid(Problem.Space)
        val params = SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(file.app.packageName)
            setSize(file.size)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(SessionParams.USER_ACTION_REQUIRED)
        }
        val id = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(id).use { session ->
                file.writeParts({ ensureActive() }, progress) { i, size, copy ->
                    val name = if (i == 0) "base.apk" else "part$i.apk"
                    session.openWrite(name, 0, size).use { out ->
                        copy(out)
                        ensureActive()
                        session.fsync(out)
                    }
                }
                val action = context.packageName + ".INSTALL." + UUID.randomUUID()
                val target = Intent(context, InstallReceiver::class.java).setAction(action)
                // PackageInstaller supplies the status and the confirmation intent on each send.
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val reply = PendingIntent.getBroadcast(context, id, target, flags)
                val pkg = file.app.packageName
                val receipt = Receipt(id, action, pkg, file.app.code, context.installed(pkg)?.lastUpdateTime ?: -1,
                    file.obb.take(20).joinToString("\n"), System.currentTimeMillis(), source = file.source.path)
                withContext(Dispatchers.Main.immediate) {
                    check(current == null)
                    try {
                        check(save(context, receipt))
                        ensureActive()
                        session.commit(reply.intentSender)
                        committed = true
                    } finally {
                        if (!committed) { save(context, null); reply.cancel() }
                    }
                }
            }
        } finally {
            if (!committed) abandon(context, id)
        }
    }
}

internal class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Sessions.receive(context, intent)
    }
}
