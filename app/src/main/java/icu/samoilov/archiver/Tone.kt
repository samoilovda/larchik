package icu.samoilov.archiver

import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.log2
import kotlin.math.pow

/** How much louder or quieter each of [Curve.CENTRES] is, in decibels. */
internal data class Curve(val on: Boolean = false, val gains: List<Float> = FLAT) {
    fun text() = (if (on) "1" else "0") + gains.joinToString("") { ";$it" }

    /** Between two sliders the sound changes evenly, without steps. */
    fun at(hz: Float): Float {
        val next = CENTRES.indexOfFirst { it >= hz }
        if (next == 0) return gains.first()
        if (next < 0) return gains.last()
        val low = log2(CENTRES[next - 1])
        val part = (log2(hz) - low) / (log2(CENTRES[next]) - low)
        return gains[next - 1] + (gains[next] - gains[next - 1]) * part
    }

    /** What is made louder must not crackle: the whole is made quieter by as much. */
    val headroom get() = -maxOf(0f, gains.max())

    companion object {
        const val LIMIT = 12f
        val CENTRES = listOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        val FLAT = CENTRES.map { 0f }
        val BASS = listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)
        val VOICE = listOf(-6f, -4f, -2f, 0f, 2f, 4f, 4f, 2f, 0f, -2f)
        val BRIGHT = listOf(0f, 0f, 0f, 0f, 0f, 0f, 2f, 3f, 5f, 6f)

        fun of(text: String?): Curve {
            val parts = text?.split(';') ?: return Curve()
            val gains = parts.drop(1).mapNotNull { it.toFloatOrNull()?.takeIf(Float::isFinite)?.coerceIn(-LIMIT, LIMIT) }
            return if (gains.size == CENTRES.size) Curve(parts[0] == "1", gains) else Curve()
        }
    }
}

/** Where the sound goes: the phone itself, a wire, or a speaker with a name of its own. */
internal data class Output(val kind: Kind, val name: String, val id: String) {
    enum class Kind { Phone, Wire, Usb, Bluetooth, Other }
    val key get() = "tone:$kind:$id"

    companion object {
        fun of(device: AudioDeviceInfo): Output {
            val name = device.productName?.toString().orEmpty().trim().takeIf { it != Build.MODEL }.orEmpty()
            return of(device.type, name, device.address)
        }

        fun of(type: Int, name: String, address: String): Output = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> Output(Kind.Phone, "", "")
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG -> Output(Kind.Wire, "", "")
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> Output(Kind.Usb, name, name)
            // Two of the same model differ in the address, as much of it as the phone tells.
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> Output(Kind.Bluetooth, name, "$name|$address")
            else -> Output(Kind.Other, name, "$type|$name")
        }
    }
}

/** The equalizer. It works on [session], which every [Player] shares, and has a curve for each [Output]. */
internal class Tone(private val audio: AudioManager, private val settings: SharedPreferences) {
    val session = audio.generateAudioSessionId()
    var output by mutableStateOf<Output?>(null); private set
    var curve by mutableStateOf(Curve()); private set
    /** Some phones have no such effect. */
    var missing by mutableStateOf(false); private set
    private var effect: DynamicsProcessing? = null

    fun route(device: AudioDeviceInfo?) {
        val now = device?.let(Output::of) ?: return
        if (now == output) { if (effect == null && curve.on && !missing) apply(); return }
        output = now
        curve = Curve.of(settings.getString(now.key, null))
        apply()
    }

    /** Before anything has sounded the phone is asked where music would go. */
    fun guess(attributes: AudioAttributes) {
        if (output != null || Build.VERSION.SDK_INT < 33) return
        route(runCatching { audio.getAudioDevicesForAttributes(attributes).firstOrNull() }.getOrNull())
    }

    fun set(next: Curve) {
        val output = output ?: return
        curve = next
        settings.edit().putString(output.key, next.text()).apply()
        apply()
    }

    /** Without it the sound takes the shortest way, and the phone spends less. */
    fun release() {
        effect?.let { runCatching { it.release() } }
        effect = null
    }

    fun apply() {
        val curve = curve
        if (!curve.on) { release(); return }
        try {
            val fx = effect ?: DynamicsProcessing(0, session, DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, BANDS, false, 0, false, 0, true).build()).also { effect = it }
            val eq = DynamicsProcessing.Eq(true, true, BANDS)
            for (i in 0 until BANDS) eq.setBand(i, DynamicsProcessing.EqBand(true, edge(i), curve.at(centre(i))))
            fx.setPreEqAllChannelsTo(eq)
            fx.setInputGainAllChannelsTo(curve.headroom)
            fx.setEnabled(true)
            missing = false
        } catch (_: RuntimeException) { release(); missing = true }
    }

    internal companion object {
        /** Thirds of an octave from 20 Hz to 20 kHz. */
        const val BANDS = 30
        fun centre(band: Int) = 1000f * 2f.pow((band - 17) / 3f)
        /** A band is told by where it ends. */
        fun edge(band: Int) = 1000f * 2f.pow((band - 16.5f) / 3f)
    }
}
