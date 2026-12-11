package tv.own.owntv.features.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Channel-number entry outside the player: digits accumulate and the number tunes after a pause.
 * Kept out of the shell composable so the root key handler stays small (its method size hit the
 * R8 verifier once the dial logic lived inline).
 */
internal class DialNumberKeys(private val scope: CoroutineScope) {
    /** What the on-screen number card shows: the digits being dialled, or a short failure line. */
    data class Hud(val text: String, val error: Boolean)

    val hud: MutableState<Hud?> = mutableStateOf(null)
    private var buffer = ""
    private var timer: Job? = null
    private var lastDigitAt = 0L

    /**
     * Returns true when the event belonged to the digits (or the HUD is showing them). [onTune]
     * returns true when it started playback, false when the number did not resolve.
     */
    fun handle(
        event: KeyEvent,
        enabled: Boolean,
        onTune: suspend (Int) -> Boolean,
        failureText: ((Int) -> String)? = null,
    ): Boolean {
        if (!enabled || event.type != KeyEventType.KeyDown) return false
        val typed = event.nativeKeyEvent.unicodeChar.toChar()
        if (typed !in '0'..'9') return false
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastDigitAt > 2500L) buffer = ""
        lastDigitAt = now
        buffer = (buffer + typed).takeLast(4)
        hud.value = Hud(buffer, error = false)
        timer?.cancel()
        timer = scope.launch {
            delay(2000)
            val number = buffer.toIntOrNull()
            var failure: String? = null
            var started = false
            val digits = buffer
            if (number != null && number > 0) started = onTune(number)
            buffer = ""
            if (started) {
                hud.value = null
            } else {
                failure = failureText?.invoke(number ?: 0) ?: digits
                hud.value = Hud(failure, error = true)
                delay(1500)
                if (hud.value?.text == failure) hud.value = null
            }
        }
        return true
    }

    fun clear() {
        timer?.cancel()
        timer = null
        buffer = ""
        hud.value = null
    }

    fun fail(message: String) {
        buffer = ""
        hud.value = Hud(message, error = true)
        scope.launch {
            delay(1500)
            if (hud.value?.text == message) hud.value = null
        }
    }
}

@Composable
internal fun rememberDialNumberKeys(scope: CoroutineScope): DialNumberKeys =
    remember(scope) { DialNumberKeys(scope) }
