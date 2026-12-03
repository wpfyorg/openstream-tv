package tv.own.owntv.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records the OpenStream TV baseline profile from the actual no-provider scaffold.
 *
 * PR 1 has no provider, no catalog and no wizard journey: a fresh install opens
 * `NoProviderScreen` at `org.wpfy.openstreamtv`. That cold launch — process start, Koin graph,
 * Room open and the Compose stage composition — is exactly what the startup profile should
 * cover, so the journey is a cold launch plus idle, with D-pad focus movement on the screen's
 * single focusable pill (OK and Back would finish the activity and end the journey, so neither
 * is pressed).
 *
 * **Must be recorded on an API 33+ device** — below that the benchmark library refuses to collect
 * without root, and the arm TV boxes this app targets are typically API 31/32. In practice that
 * means an Android TV **emulator** (API 33+, x86_64 image), with exactly one device attached:
 *
 * ```powershell
 * ./gradlew :app:generateBaselineProfile
 * ```
 *
 * There is no per-variant `generate<Flavor>ReleaseBaselineProfile` task here — `mergeIntoMain = true`
 * collapses them into that one. It records against :app's **x86_64** flavor, which this module pins
 * with `missingDimensionStrategy("abi", "x86_64")`: the arm `standard` APK cannot install on an
 * x86_64 emulator, and the emulator is the only place recording can happen.
 *
 * `mergeIntoMain = true` in `app/build.gradle.kts` puts the result in
 * `app/src/main/generated/baselineProfiles/` so the emulator-recorded profile also ships in the
 * `standard` (arm) APK — the profile is a list of code paths, not machine code, so this is correct.
 * **Regenerate it whenever the startup path changes materially** — a stale profile silently stops
 * helping, it does not fail the build.
 *
 * Unlike the former playlist-driven journey, this one needs no prior setup: the install the task
 * performs already lands on the no-provider screen, so no wizard step, playlist import or catalog
 * has to be prepared first.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(
        packageName = PACKAGE,
        // Also emit the startup profile — the subset ART compiles before the first frame.
        includeInStartupProfile = true,
    ) {
        pressHome()
        startActivityAndWait()
        device.waitForIdle()
        settle()

        // NoProviderScreen's only focusable is its Exit pill. Move focus without activating it
        // (OK/Back would finish the activity) so the focus system is part of the recording.
        device.pressDPadDown()
        settle()
        device.pressDPadUp()
        settle()
    }

    /** Give Compose a beat to actually run the frames we want recorded. */
    private fun androidx.benchmark.macro.MacrobenchmarkScope.settle() {
        device.waitForIdle()
        Thread.sleep(SETTLE_MS)
    }

    private companion object {
        const val PACKAGE = "org.wpfy.openstreamtv"
        const val SETTLE_MS = 350L
    }
}
