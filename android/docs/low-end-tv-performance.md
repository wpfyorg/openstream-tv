# Measuring D-pad responsiveness on a low-end TV

Use a 1080p, 2 GiB ARM32 set-top box as the first target. Android's low-RAM flag alone is not a reliable way to recognize this class. The native app uses the existing cached `PlayerBudget.lowSpec` (low-RAM **or** under 3 GiB) for decorative effects. This does not reduce fullscreen video resolution, change buffering, disable audio, or change focus, selection or long-press behavior.

## Where work belongs

- **Guide:** a cursor move should update the selected cell, not scan the catalogue. The grid keeps keyed lazy rows and bounded programme prefetch. The number-column width is derived once per channel-list change; only the two numeric extremes need formatting.
- **Home:** the ten-second Trending timer pauses on focus or when folded. Its progress ticks redraw only the active indicator, not the hero, text or image layouts.
- **Controls:** render the focus ring immediately. On low-spec hardware the Stage controls skip decorative tile transforms and the solid backdrop stays still rather than pulsing the whole window. The focusable FX rows (including Settings options) keep an unscaled, unclipped graphics layer: that lets Compose re-record the two changed rows rather than their enclosing list. This boundary is present whether or not a row has focus; it does not animate or force an offscreen bitmap. The navigation rail changes width once rather than remeasuring each row on every frame; sliding it on or off screen only updates its layer. Newly loaded images don't crossfade. A switch can still change smoothly: a single draw-phase value drives the colors and thumb, with no row remeasurement.
- **Overlays:** animate the foreground only where it helps. Keep D-pad targets, scrims and dismissal live from the first frame. Text entry, PINs, login dialogs and video are not entry-animation targets. Respect Animations Off and platform animator scaling.

## Provision the isolated QA build

The regular Gradle flavors and public releases **do not** install as `org.wpfy.openstreamtv.nativeqa`. Use the APK from the maintainer's approved QA handoff for the exact signed revision, with its SHA-256 and QA signing-certificate digest. Maintainers generate it in a disposable archive of that revision: add only `applicationIdSuffix = ".nativeqa"` inside `android/app/build.gradle.kts`'s **debug** build type, then run `:app:assembleStandardDebug` from `android/` with the established QA debug signer. Do not edit release identity, use a production key, or distribute this build through the updater.

Verify the APK hash, package/ABI with `aapt2 dump badging`, and signer with `apksigner verify --print-certs`. On the assigned device only, install the verified artifact in place with `adb install -r /path/to/verified-qa.apk`. Stop on a signer mismatch; never uninstall or clear data to get around it. Launch the QA app, not the production app. If no approved QA artifact or signing identity is available, skip the on-box comparison.

## A repeatable on-box comparison

Use an approved, already-paired test device and only the isolated QA package. Match the device, refresh rate, app variant/signing configuration, catalogue, profile, theme, scale, animation settings and thermal conditions across builds. Note any difference. Debug and release frame distributions are not directly comparable.

1. Verify the QA app is in front, the expected non-sensitive view is open, and there is no editor or unexpected dialog. Do not proceed through a PIN/login screen or restart the app during a sample. Warm the existing rows once; keep sync, downloads and previews out of the UI-only run.
2. Choose **one** workload per window, with the same start focus and cadence (for example four distinct D-pad presses per second). In Guide, traverse 20 populated rows down and back, then traverse programme cells. In Home, traverse the same visible row and return; measure an unfolded, unfocused multi-item Trending hero separately. For an idle-shell case, leave the same solid backdrop visible for 30 seconds. Test held-key repeat, OK/long-OK and Back separately and verify the destination, not just frame counts.
3. With the already selected device (`ANDROID_SERIAL` locally, never include it in a report), reset **only the app's HWUI statistics** just before the sequence. Save only aggregate output after it:

   ```sh
   set -eu
   : "${ANDROID_SERIAL:?Select the assigned test device locally first}"
   pkg=org.wpfy.openstreamtv.nativeqa
   pid_before=$(adb shell pidof "$pkg")
   adb shell dumpsys gfxinfo "$pkg" reset >/dev/null
   # Run exactly one workload here, outside any authorization screen.
   test -n "$pid_before" && test "$pid_before" = "$(adb shell pidof "$pkg")" &&
     adb shell dumpsys gfxinfo "$pkg" | python3 android/tools/perf/summarize_hwui.py
   ```

4. Repeat at least three times per workload/build. Record the build SHA, duration, key count, rendered frames, janky frames/rate, p50/p95/p99 frame duration and available slow-UI/bitmap counters **per window**. Report the spread across runs, not just the best sample. Use the actual refresh budget (16.7 ms at 60 Hz; 20 ms at 50 Hz). Vendor jank counters and percentiles are not input-to-photon measurements. An idle screen drawing fewer or no frames is expected: the summarizer emits just the two zero counts in that case, not a rate or percentiles. Keep cold-start samples separate.
5. Repeat with the same preview/video enabled only as a separate workload. HWUI does **not** measure decoded video continuity, licence renewal, audio progression or network buffering. A clean UI window does not certify playback, and a slow stream does not establish sluggish D-pad handling.

### Diagnose a slow first frame separately

For one user-selected native tune on the QA build, compare the debug-only `OSTNativePlayback` numeric markers. `resolution_ms` measures the provider resolver; `prepare_setup_ms` measures the synchronous preparation call. `first_manifest_loaded_ms`, `clock_sync_loaded_ms` (if applicable), `first_media_loaded_ms`, `drm_session_acquired_ms`, `keys_ready_ms`, `video_decoder_ready_ms` and `first_frame_ms` are **offsets from the same prepare**, not durations to add. Only the first attributable event of each kind before the first frame is timed. Some stages overlap or don't occur (for example, clear media has no DRM session). A late keys-ready event alone does not establish a slow licence server. A host timer started before ADB foreground/IME guards is not the viewer's button-to-picture time. Compare cold and warm attempts separately, at the same channel, protocol and quality. No URLs, request/response contents, keys or channel/session identifiers are needed.

The summarizer reads stdin, emits only numeric fields and rejects missing or multiple processes. Do not attach raw dumps, traces, screenshots, UI text, transport addresses or streams. Signed release and on-device acceptance remain separate checks.
