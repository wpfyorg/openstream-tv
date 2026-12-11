package tv.own.owntv.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.lowSpecFocusLayer
import tv.own.owntv.ui.stage.switchDrawFraction

class StageMotionContractTest {
    private fun source(name: String) = File("src/main/java/tv/own/owntv/$name.kt").readText()

    @Test fun `low spec FX rows have a stable unscaled draw boundary without layering other tiles`() {
        val base = object : Modifier.Element {}
        val row = base.lowSpecFocusLayer(StageFocus.FX)
        assertEquals(base.then(Modifier.graphicsLayer(scaleX = 1f, scaleY = 1f, alpha = 1f, clip = false)), row)
        for (style in listOf(StageFocus.FILLED, StageFocus.PRIMARY, StageFocus.POSTER)) {
            assertSame(base, base.lowSpecFocusLayer(style))
        }
    }

    @Test fun `switch travel is relative to start exactly once`() {
        assertEquals(0f, switchDrawFraction(0f, LayoutDirection.Ltr), 0f)
        assertEquals(1f, switchDrawFraction(1f, LayoutDirection.Ltr), 0f)
        assertEquals(1f, switchDrawFraction(0f, LayoutDirection.Rtl), 0f)
        assertEquals(0.75f, switchDrawFraction(0.25f, LayoutDirection.Rtl), 0f)
        assertEquals(0f, switchDrawFraction(1f, LayoutDirection.Rtl), 0f)
    }

    @Test fun `only opted in panels move and neither scrim nor toast timer waits for entry`() {
        val popup = source("ui/stage/StagePopup")
        assertTrue(popup.contains("animateEntry: Boolean = false"))
        assertTrue(popup.contains("if (animateEntry) Modifier.stageEntry() else Modifier"))
        assertTrue(popup.contains("background(StageColors.Scrim).trapAllFocusExit().focusGroup()"))
        val toast = source("ui/components/InAppToast")
        assertTrue(toast.contains("LaunchedEffect(state.tick)"))
        assertFalse(toast.substringAfter("fun InAppToast(state:").substringBefore("Text(").contains(".stageEntry()"))
        assertTrue(toast.substringAfter("Text(").contains(".stageEntry()"))
    }
}
