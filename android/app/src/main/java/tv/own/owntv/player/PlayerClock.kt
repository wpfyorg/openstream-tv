package tv.own.owntv.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin
import tv.own.owntv.R
import tv.own.owntv.ui.format.rememberBestDateFormatter
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.theme.hudAccent
import tv.own.owntv.ui.theme.hudInk
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText

/**
 * The Final Player's clock card, top-right: a white clock face, the current time and date.
 *
 * An archive gets a second column in the accent: the programme's own wall-clock instant. A lone
 * real clock would read 10:00 over a picture from yesterday afternoon, which is worse than showing
 * no clock at all. Labels stay above each column, as they did in the old centred clock, because a
 * bare "13:00" can look like a broken device clock.
 */
@Composable
internal fun PlayerClock(watchingMs: Long?, modifier: Modifier = Modifier) {
    val formatTime = rememberSystemTimeFormatter()
    val formatDate = rememberBestDateFormatter("EEEdMMM")
    // Minute precision is all that is displayed, so a 10 s tick keeps it honest without waking the
    // frame loop pointlessly. The HUD is only on screen in bursts anyway.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(10_000); nowMs = System.currentTimeMillis() } }

    Row(
        modifier
            .playerGlass(22.mpx)
            .heightIn(min = 80.mpx)
            .padding(horizontal = 18.mpx, vertical = 10.mpx),
        horizontalArrangement = Arrangement.spacedBy(14.mpx),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ClockGlyph(timeMs = watchingMs ?: nowMs)
        if (watchingMs != null) {
            ClockColumn(
                label = stringResource(R.string.content_clock_programme),
                time = formatTime(watchingMs),
                date = formatDate(watchingMs),
                labelColor = hudAccent,
                timeColor = hudAccent,
                dateColor = hudAccent.copy(alpha = 0.75f),
            )
            Box(Modifier.height(38.mpx).width(1.mpx).background(hudInk.copy(alpha = 0.18f)))
            ClockColumn(
                label = stringResource(R.string.content_clock_current),
                time = formatTime(nowMs),
                date = formatDate(nowMs),
                labelColor = hudInk.copy(alpha = 0.45f),
                timeColor = hudInk,
                dateColor = hudInk.copy(alpha = 0.55f),
                compact = true,
            )
        } else {
            Column {
                Text(
                    formatTime(nowMs),
                    style = stageText(26, 700),
                    color = hudInk,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    formatDate(nowMs).uppercase(),
                    style = stageText(13, 500).copy(letterSpacing = 1.6.sp),
                    color = hudInk.copy(alpha = 0.62f),
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ClockColumn(
    label: String,
    time: String,
    date: String,
    labelColor: Color,
    timeColor: Color,
    dateColor: Color,
    compact: Boolean = false,
) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(
            label.uppercase(),
            style = stageText(if (compact) 11 else 12, 700).copy(letterSpacing = 1.2.sp),
            color = labelColor,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Text(
            time,
            style = stageText(if (compact) 20 else 26, 700),
            color = timeColor,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
        Text(
            date.uppercase(),
            style = stageText(11, 500).copy(letterSpacing = 0.8.sp),
            color = dateColor,
            maxLines = 1,
        )
    }
}

/** A white clock face with hands set to [timeMs]. Decorative only; the time and date are text beside it. */
@Composable
private fun ClockGlyph(timeMs: Long) {
    val calendar = remember(timeMs) { java.util.Calendar.getInstance().apply { this.timeInMillis = timeMs } }
    val hour = calendar.get(java.util.Calendar.HOUR)
    val minute = calendar.get(java.util.Calendar.MINUTE)
    Canvas(Modifier.size(46.mpx)) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension / 2f
        drawCircle(Color.White, radius, center)
        val handColor = Color(0xFF111214)
        fun end(angleDeg: Float, length: Float): Offset {
            val a = Math.toRadians((angleDeg - 90f).toDouble())
            return Offset(center.x + cos(a).toFloat() * length, center.y + sin(a).toFloat() * length)
        }
        val hourAngle = (hour % 12 + minute / 60f) * 30f
        val minuteAngle = minute * 6f
        drawLine(handColor, center, end(hourAngle, radius * 0.48f), strokeWidth = radius * 0.13f, cap = StrokeCap.Round)
        drawLine(handColor, center, end(minuteAngle, radius * 0.66f), strokeWidth = radius * 0.10f, cap = StrokeCap.Round)
        drawCircle(handColor, radius * 0.09f, center)
    }
}
