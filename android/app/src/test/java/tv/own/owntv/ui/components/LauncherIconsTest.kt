package tv.own.owntv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import tv.own.owntv.core.brand.AppIcon

class LauncherIconsTest {
    @Test
    fun eggshellIsNotOfferedBecauseItsLauncherEntryIsPixel() {
        assertFalse(AppIcon.EGGSHELL in launcherIcons)
        assertEquals(AppIcon.PIXEL, effectiveAppIcon(AppIcon.EGGSHELL))
    }

    @Test
    fun everyOtherColourIsOfferedAndKept() {
        assertEquals(AppIcon.entries.filter { it != AppIcon.EGGSHELL }, launcherIcons)
        assertEquals(AppIcon.BOARD, effectiveAppIcon(AppIcon.BOARD))
    }
}
