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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** The channel-number card's state, matching the three concept variants. */
internal sealed interface DialHud {
    data class Typing(val digits: String) : DialHud
    data class Resolved(val digits: String, val name: String) : DialHud
    data class NoMatch(val digits: String, val number: Int) : DialHud
}

/**
 * Channel-number entry outside the player: digits accumulate, the number tunes after a pause, and
 * the card shows four fixed slots so numbers past 999 fit. Kept out of the shell composable so the
 * root key handler stays small (the R8 verifier rejected the class once this lived inline).
 */
internal class DialNumberKeys(private val scope: CoroutineScope) {
    val hud: MutableState<DialHud?> = mutableStateOf(null)
    private var buffer = ""
    private var timer: Job? = null
    private var lastDigitAt = 0L

    /** Returns true when the event belonged to the digits. [onTune] returns the channel name or null. */
    fun handle(
        event: KeyEvent,
        enabled: Boolean,
        onTune: suspend (Int) -> String?,
    ): Boolean {
        if (!enabled || event.type != KeyEventType.KeyDown) return false
        val typed = event.nativeKeyEvent.unicodeChar.toChar()
        if (typed !in '0'..'9') return false
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastDigitAt > 2500L) buffer = ""
        lastDigitAt = now
        buffer = (buffer + typed).takeLast(4)
        hud.value = DialHud.Typing(buffer)
        timer?.cancel()
        timer = scope.launch {
            delay(2000)
            val number = buffer.toIntOrNull()
            val digits = buffer
            buffer = ""
            if (number != null && number > 0) {
                val name = onTune(number)
                // A newer digit cancelled this timer while the lookup was running, and the caller's
                // runCatching turned that cancellation into a null result: stop before writing the old
                // digits back over the newer Typing card.
                ensureActive()
                if (name != null) {
                    hud.value = DialHud.Resolved(digits, name)
                    delay(1400)
                } else {
                    hud.value = DialHud.NoMatch(digits, number)
                    delay(1600)
                }
            } else {
                hud.value = null
            }
            hud.value = null
        }
        return true
    }

    /** Back clears the card before it navigates. */
    fun clearOnBack(): Boolean {
        if (hud.value == null) return false
        clear()
        return true
    }

    fun clear() {
        timer?.cancel()
        timer = null
        buffer = ""
        hud.value = null
    }
}

@Composable
internal fun rememberDialNumberKeys(scope: CoroutineScope): DialNumberKeys =
    remember(scope) { DialNumberKeys(scope) }
