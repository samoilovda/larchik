package icu.samoilov.archiver.ui

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import icu.samoilov.archiver.ArchiverModel
import icu.samoilov.archiver.R
import icu.samoilov.archiver.install.Installations
import icu.samoilov.archiver.install.Problem
import icu.samoilov.archiver.install.Sessions
import kotlinx.coroutines.delay

private val Problem.text get() = when (this) {
    Problem.Damaged -> R.string.install_damaged
    Problem.Encrypted -> R.string.install_encrypted
    Problem.MissingBase -> R.string.install_missing
    Problem.SeveralBases -> R.string.install_many
    Problem.Mixed -> R.string.install_mixed
    Problem.Processor -> R.string.install_processor
    Problem.Android -> R.string.install_android
    Problem.Signature -> R.string.install_signature
    Problem.Older -> R.string.install_older
    Problem.Space -> R.string.install_space
    Problem.Cancelled -> R.string.install_cancelled
    Problem.Blocked -> R.string.install_blocked
    Problem.Failed -> R.string.install_failed
    Problem.Interrupted -> R.string.install_interrupted
}

@Composable
private fun Failure(problem: Problem, detail: String?, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(if (problem == Problem.Interrupted) R.string.app_name else R.string.install_failed)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                if (problem != Problem.Failed) Text(stringResource(problem.text))
                if (!detail.isNullOrBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
internal fun InstallDialogs(model: ArchiverModel) {
    val activity = LocalActivity.current ?: return
    val installs = model.installs
    val receipt = Sessions.current
    val owner = LocalLifecycleOwner.current
    if (receipt != null) {
        val close = { Sessions.dismiss(activity); installs.close() }
        when {
            !receipt.finished -> {
                LaunchedEffect(receipt, owner) {
                    owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        if (receipt.confirmation != null && !receipt.asked) Sessions.confirm(activity, receipt)
                        else while (Sessions.current === receipt) {
                            delay(3000)
                            Sessions.reconcile(activity, receipt)
                        }
                    }
                }
                if (model.busy == null) AlertDialog(
                    onDismissRequest = {},
                    title = { Text(stringResource(R.string.install_wait)) },
                    text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                    confirmButton = {
                        if (receipt.asked) TextButton({ Sessions.confirm(activity, receipt) }) { Text(stringResource(R.string.install_ask)) }
                    },
                    dismissButton = { TextButton({ Sessions.finish(activity, receipt, Problem.Cancelled) }) { Text(stringResource(R.string.cancel)) } },
                )
            }
            receipt.problem != null -> Failure(receipt.problem, receipt.detail, close)
            receipt.waitsForExtras -> LaunchedEffect(receipt, model.busy) { installs.extras(receipt) }
            else -> {
                val launch = remember(receipt) { runCatching { activity.packageManager.getLaunchIntentForPackage(receipt.pkg) }.getOrNull() }
                AlertDialog(
                    onDismissRequest = close,
                    title = { Text(stringResource(R.string.installed)) },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                            Text(receipt.pkg)
                            if (receipt.extras == true) Text(stringResource(R.string.install_obb_done))
                            else if (receipt.obb.isNotEmpty()) Text(stringResource(R.string.install_obb, receipt.obb))
                        }
                    },
                    confirmButton = {
                        if (launch != null) TextButton({
                            close()
                            try { activity.startActivity(launch) } catch (_: Exception) { model.error = activity.getString(R.string.no_app) }
                        }) { Text(stringResource(R.string.launch_app)) }
                    },
                    dismissButton = { TextButton(close) { Text(stringResource(R.string.install_done)) } },
                )
            }
        }
        return
    }
    LifecycleResumeEffect(model.busy, installs.review) {
        installs.resume(activity)
        onPauseOrDispose {}
    }
    if (model.busy != null) return
    installs.error?.let {
        Failure(it.problem, it.detail) { installs.error = null }
        return
    }
    val review = installs.review ?: return
    if (installs.explain) {
        AlertDialog(
            onDismissRequest = { installs.explain = false },
            text = { Text(stringResource(R.string.install_allow)) },
            confirmButton = { TextButton({ installs.settings(activity) }) { Text(stringResource(R.string.install_settings)) } },
            dismissButton = { TextButton({ installs.explain = false }) { Text(stringResource(R.string.cancel)) } },
        )
    } else Review(installs, review)
}

private fun String.display() = filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(100)

@Composable
private fun Review(installs: Installations, item: Installations.Review) {
    val context = LocalActivity.current ?: return
    val data = item.data
    // A refusal does not stop the installation: the person then hears where the extra files are.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { installs.request(context) }
    val install = { if (installs.asksToWrite) ask.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else installs.request(context) }
    val name = data?.label?.display()?.takeIf { it.isNotBlank() } ?: data?.app?.packageName ?: item.source.name
    AlertDialog(
        onDismissRequest = installs::close,
        title = { Text(name, maxLines = 2) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                item.icon?.let { Image(it.asImageBitmap(), null, Modifier.size(56.dp)) }
                if (item.problem != null) Text(stringResource(item.problem.text))
                if (data != null) {
                    val app = data.app
                    if (name != app.packageName) Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.install_version, app.version?.display()?.ifBlank { null } ?: app.code.toString(), size(context, data.size)))
                    val old = item.version?.display()?.ifBlank { null } ?: item.code.toString()
                    Text(when {
                        item.code == null -> stringResource(R.string.install_new)
                        item.code < app.code -> stringResource(R.string.install_update, old)
                        item.code == app.code -> stringResource(R.string.install_same)
                        else -> stringResource(R.string.install_previous, old)
                    })
                }
                TextButton(installs::archive) { Text(stringResource(R.string.open_as_archive)) }
            }
        },
        confirmButton = { if (data != null) TextButton(install) { Text(stringResource(R.string.install)) } },
        dismissButton = { TextButton(installs::close) { Text(stringResource(R.string.cancel)) } },
    )
}
