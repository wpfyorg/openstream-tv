package tv.own.owntv.features.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Log
import androidx.core.content.IntentCompat
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.settings.SettingsRepository

/**
 * App-owned signed updater.
 *
 * It deliberately does not use core's generic [tv.own.owntv.core.update.UpdateManager]: that manager
 * reads GitHub's `releases/latest` and accepts any `.apk` asset whose name contains `x86_64` (or
 * does not), so it would offer the retired bundled-server companion or an OpenWrt package. This
 * class instead:
 *
 *  - selects only `openstream-tv-native-android-<version>-<flavor>.apk` from a stable release in
 *    [OPENSTREAM_RELEASE_REPO], on an official `github.com` release-download URL;
 *  - compares the tag-derived versionCode with the installed app before downloading;
 *  - bounds both the JSON and APK reads, and validates every redirect hop before contacting it;
 *  - verifies package name, the exact active signer set, versionName/versionCode, debuggability and
 *    minSdk from the downloaded APK before opening a PackageInstaller session; and
 *  - forces Android's user-confirmation install flow. Nothing installs quietly.
 *
 * It never touches providers, OTPs, ADB or a user-supplied URL.
 */
internal class AppUpdateManager(
    private val context: Context,
    private val settings: SettingsRepository,
) {

    sealed interface Failure {
        data class CheckHttp(val code: Int) : Failure
        data object CheckNetwork : Failure
        data object InvalidReleaseResponse : Failure
        data object NoCompatibleApk : Failure
        data class DownloadHttp(val code: Int) : Failure
        data object DownloadNetwork : Failure
        data object EmptyDownload : Failure
        data class NotEnoughSpace(val requiredBytes: Long) : Failure
        data object DamagedDownload : Failure
        data object DownloadTooLarge : Failure
        data object Install : Failure
        data class InstallRejected(val message: String?) : Failure
        data class UnsafeInstall(val reason: UnsafeInstallReason) : Failure
    }

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data object NoNativeRelease : State
        data class Available(val info: NativeRelease) : State
        data class Downloading(val percent: Int) : State
        data class Installing(val info: NativeRelease) : State
        data class Failed(val failure: Failure, val retryInfo: NativeRelease? = null) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * The system installer's confirmation intent, waiting for a foreground Activity to launch it.
     * The receiver that gets STATUS_PENDING_USER_ACTION may run while the app is backgrounded; an
     * Application.startActivity there is silently suppressed on Android 14+, so the Activity owns
     * the launch and acknowledges it through [onConfirmationLaunched].
     */
    private val _confirmation = MutableStateFlow<Intent?>(null)
    val confirmation: StateFlow<Intent?> = _confirmation.asStateFlow()

    /** Bounds how long a confirmation can wait for the app to come back before it is abandoned. */
    private var confirmationTimeout: Job? = null

    /** What the About/Settings screens display; the build's own versionName. */
    val currentVersion: String = BuildConfig.VERSION_NAME

    private val apiClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        // Redirects are followed by hand so every hop can be checked before it is contacted.
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** One check/download/install at a time; the state CAS also rejects a rapid second tap. */
    private val actionLock = Mutex()

    /** Serializes the Installing transition and cancellation against the in-flight install write. */
    private val installLock = Any()

    /** Invalidated by [cancelInstall]; an install that observes a newer value abandons its session. */
    private var installGeneration = 0L

    @Volatile
    private var pendingSessionId: Int? = null

    @Volatile
    private var pendingRelease: NativeRelease? = null

    init {
        // A process that died mid-install can leave a staged APK in the cache; never reuse it.
        cleanupStaleUpdateFiles()
    }

    fun check() {
        val current = _state.value
        if (current is State.Checking || current is State.Downloading || current is State.Installing) return
        if (pendingSessionId != null) return
        if (!_state.compareAndSet(current, State.Checking)) return
        scope.launch { actionLock.withLock { runCheck() } }
    }

    private suspend fun runCheck() {
        try {
            val installed = installedBuild()
            val json = readReleaseJson()
            val selection = UpdateReleaseParser.select(
                json = json,
                deviceAbis = Build.SUPPORTED_ABIS.toList(),
                installedVersionCode = installed.versionCode,
            )
            runCatching { settings.recordUpdateCheck(System.currentTimeMillis()) }
            val next = when (selection) {
                is ReleaseSelection.Available -> State.Available(selection.release)
                ReleaseSelection.UpToDate -> State.UpToDate
                ReleaseSelection.NoNativeRelease -> State.NoNativeRelease
                ReleaseSelection.UnsupportedDevice -> State.Failed(Failure.NoCompatibleApk)
            }
            if (_state.value is State.Checking) _state.value = next
        } catch (error: Exception) {
            Log.w(TAG, "update check failed: ${error.javaClass.simpleName}")
            if (_state.value is State.Checking) {
                _state.value = State.Failed(failureFor(error, checking = true))
            }
        }
    }

    fun downloadAndInstall() {
        val current = _state.value as? State.Available ?: return
        if (!_state.compareAndSet(current, State.Downloading(0))) return
        val info = current.info
        val generation = synchronized(installLock) { ++installGeneration }
        scope.launch { actionLock.withLock { performInstall(info, generation) } }
    }

    private fun performInstall(info: NativeRelease, generation: Long) {
        var downloaded: File? = null
        try {
            val installed = installedBuild()
            val preflight = UpdateInstallPolicy.preflight(installed, info, BuildConfig.DEBUG)
            if (preflight is InstallDecision.Blocked) {
                throw UnsafeInstallException(preflight.reason)
            }
            val file = download(info)
            downloaded = file
            val archive = archiveBuild(file)
            val decision = UpdateInstallPolicy.decide(
                installed = installed,
                downloaded = archive,
                expected = info,
                debugBuild = BuildConfig.DEBUG,
                installedPackageName = context.packageName,
                deviceSdkInt = Build.VERSION.SDK_INT,
            )
            if (decision is InstallDecision.Blocked) {
                throw UnsafeInstallException(decision.reason)
            }
            // From here on the system installer owns the session; keep the state explicit so a
            // second tap cannot start another download or overtake the install callback. The same
            // lock makes a cancel either win before this point or see the release it restores.
            synchronized(installLock) {
                if (installGeneration != generation) throw InstallCancelledException()
                pendingRelease = info
                _state.value = State.Installing(info)
            }
            install(file, info, generation)
        } catch (error: Exception) {
            if (error !is InstallCancelledException) {
                if (error is UnsafeInstallException) {
                    Log.w(TAG, "install blocked: ${error.reason.name}")
                } else {
                    Log.w(TAG, "update download failed: ${error.javaClass.simpleName}")
                }
                _state.value = State.Failed(failureFor(error, checking = false), info)
            }
        } finally {
            downloaded?.delete()
        }
    }

    fun retry() {
        val failed = _state.value as? State.Failed ?: return
        val info = failed.retryInfo
        if (info == null || failed.failure.requiresFreshCheck()) {
            check()
        } else {
            _state.value = State.Available(info)
            downloadAndInstall()
        }
    }

    fun reset() {
        when (_state.value) {
            is State.Checking, is State.Downloading, is State.Installing -> return
            else -> _state.value = State.Idle
        }
    }

    /**
     * Abandons an install that is waiting for the system confirmation. This is the explicit escape
     * from [State.Installing]: a suppressed or forgotten confirmation must never lock the updater
     * for the rest of the process. The already-downloaded release becomes available to retry.
     */
    fun cancelInstall() {
        synchronized(installLock) {
            if (_state.value !is State.Installing) return
            val info = pendingRelease
            installGeneration++
            pendingSessionId?.let(::abandonSession)
            clearPending()
            Log.i(TAG, "install cancelled before confirmation")
            _state.value = info?.let { State.Available(it) } ?: State.Idle
        }
    }

    /**
     * Called by the foreground Activity after it launched [confirmation] (or failed to). A successful
     * launch replaces the pre-launch timer with a bounded post-launch watchdog; the system installer
     * owns the session, but a dropped terminal callback must not leave [State.Installing] forever.
     */
    fun onConfirmationLaunched(launched: Boolean) {
        synchronized(installLock) {
            val pending = _confirmation.value ?: return
            if (!launched) {
                if (_confirmation.compareAndSet(pending, null)) failInstall(null)
                return
            }
            if (_confirmation.compareAndSet(pending, null)) {
                confirmationTimeout?.cancel()
                val sessionId = pendingSessionId
                if (sessionId == null) {
                    failInstall(null)
                } else {
                    // A launched installer is not proof of a terminal callback. Keep a bounded
                    // post-launch watchdog so a dropped STATUS_SUCCESS/ABORTED (or an installer
                    // Activity dismissed by the OEM) cannot leave Installing stuck for the process.
                    confirmationTimeout = scope.launch {
                        delay(INSTALL_WATCHDOG_MS)
                        expireInstall(
                            sessionId,
                            "install result did not arrive after the confirmation was opened",
                        )
                    }
                }
            }
        }
    }

    /**
     * Result of the app-private [UpdateInstallReceiver]. Only a callback for the exact session this
     * process committed is accepted; a stale or spoofed broadcast is ignored without changing state.
     */
    internal fun onInstallResult(intent: Intent) {
        if (intent.component?.className != UpdateInstallReceiver::class.java.name) return
        if (intent.action != installStatusAction) return
        val callbackSession = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, NO_SESSION_ID)
        if (!UpdateInstallPolicy.isCurrentSession(pendingSessionId, callbackSession)) return

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> showInstallConfirmation(intent, message)
            PackageInstaller.STATUS_SUCCESS -> synchronized(installLock) {
                if (pendingSessionId != callbackSession) return
                clearPending()
                Log.i(TAG, "update installed")
                _state.value = State.UpToDate
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> synchronized(installLock) {
                if (pendingSessionId != callbackSession) return
                val info = pendingRelease
                clearPending()
                Log.i(TAG, "update cancelled by user")
                _state.value = info?.let { State.Available(it) } ?: State.Idle
            }
            else -> {
                Log.w(TAG, "install refused status=$status")
                failInstall(message)
            }
        }
    }

    private fun showInstallConfirmation(intent: Intent, message: String?) {
        val confirmation = IntentCompat.getParcelableExtra(
            intent,
            Intent.EXTRA_INTENT,
            Intent::class.java,
        )
        // Never launch this app (or our receiver) from a callback intent. The system installer's
        // confirmation activity is the only intent this path is allowed to hand to startActivity.
        if (confirmation == null ||
            confirmation.component?.packageName == context.packageName ||
            confirmation.component?.className == UpdateInstallReceiver::class.java.name
        ) {
            failInstall(message)
            return
        }
        confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        synchronized(installLock) {
            // A cancel or a newer session may have won while the broadcast was being parsed. Only
            // publish a confirmation for the session that is still Installing right now.
            if (_state.value !is State.Installing) return
            val sessionId = pendingSessionId ?: run {
                failInstall(message)
                return
            }
            _confirmation.value = confirmation
            confirmationTimeout?.cancel()
            confirmationTimeout = scope.launch {
                delay(CONFIRMATION_WINDOW_MS)
                val pending = _confirmation.value
                if (pending != null && pendingSessionId == sessionId && _confirmation.compareAndSet(pending, null)) {
                    expireInstall(sessionId, "install confirmation was not opened before the foreground window expired")
                }
            }
        }
    }

    /** Ends an install whose confirmation or result never arrived, but only for the live session. */
    private fun expireInstall(sessionId: Int, reason: String) {
        synchronized(installLock) {
            if (_state.value !is State.Installing || pendingSessionId != sessionId) return
            Log.w(TAG, reason)
            pendingSessionId?.let(::abandonSession)
            val info = pendingRelease
            clearPending()
            _state.value = State.Failed(Failure.InstallRejected(null), info)
        }
    }

    private fun requireActiveInstall(generation: Long) {
        val cancelled = synchronized(installLock) { installGeneration != generation }
        if (cancelled) throw InstallCancelledException()
    }

    private fun failInstall(message: String?) {
        synchronized(installLock) {
            pendingSessionId?.let(::abandonSession)
            val info = pendingRelease
            clearPending()
            _state.value = State.Failed(
                Failure.InstallRejected(message?.takeIf { it.isNotBlank() }),
                info,
            )
        }
    }

    private fun readReleaseJson(): String {
        val request = Request.Builder()
            .url(OPENSTREAM_RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .header("X-GitHub-Api-Version", GITHUB_API_VERSION)
            .build()
        apiClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw CheckHttpException(response.code)
            return readBounded(response.body.source(), MAX_RELEASE_JSON_BYTES)
                ?: throw ReleaseFormatException()
        }
    }

    private fun download(release: NativeRelease): File {
        val directory = File(context.cacheDir, UPDATE_DIRECTORY)
        if (!directory.isDirectory && !directory.mkdirs()) throw InstallException()
        val target = File(directory, UPDATE_FILE_NAME)
        target.delete()
        try {
            var url = release.assetUrl
            var redirects = 0
            while (true) {
                // The first URL and every redirect target are checked before the next request.
                if (!isAllowedDownloadUrl(url)) throw ReleaseFormatException()
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.android.package-archive")
                    .header("User-Agent", USER_AGENT)
                    .build()
                downloadClient.newCall(request).execute().use { response ->
                    if (response.code in REDIRECT_CODES) {
                        if (redirects >= UpdateDownloadPolicy.MAX_REDIRECTS) {
                            throw DownloadHttpException(response.code)
                        }
                        url = UpdateDownloadPolicy.resolveRedirect(
                            url,
                            response.header("Location"),
                        ) ?: throw ReleaseFormatException()
                        redirects++
                        return@use
                    }
                    if (!response.isSuccessful) throw DownloadHttpException(response.code)
                    if (!isAllowedDownloadUrl(response.request.url.toString())) {
                        throw ReleaseFormatException()
                    }
                    val length = response.body.contentLength()
                    if (length > MAX_UPDATE_APK_BYTES) throw DownloadTooLargeException()
                    if (length > 0 && directory.usableSpace < length * 2L) {
                        throw NotEnoughSpaceException(length * 2L)
                    }
                    writeBounded(response.body.byteStream(), target, length)
                    return target
                }
            }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    private fun writeBounded(input: InputStream, target: File, declaredLength: Long) {
        var total = 0L
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        target.outputStream().use { output: OutputStream ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_UPDATE_APK_BYTES) throw DownloadTooLargeException()
                output.write(buffer, 0, read)
                if (declaredLength > 0) {
                    _state.value = State.Downloading(((total * 100L) / declaredLength).toInt().coerceIn(0, 100))
                }
            }
        }
        if (total == 0L) throw EmptyDownloadException()
        if (declaredLength > 0 && total != declaredLength) throw DamagedDownloadException()
    }

    private fun installedBuild(): InstalledBuild {
        val info = context.packageManager.getPackageInfo(context.packageName, packageFlags())
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return InstalledBuild(
            packageName = info.packageName,
            versionCode = versionCodeOf(info),
            versionName = info.versionName.orEmpty(),
            signerHashes = activeSignerHashes(info),
            debuggable = debuggable,
        )
    }

    private fun archiveBuild(file: File): DownloadedApk {
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, packageFlags())
            ?: throw DamagedDownloadException()
        val app = info.applicationInfo
        return DownloadedApk(
            packageName = info.packageName,
            versionCode = versionCodeOf(info),
            versionName = info.versionName.orEmpty(),
            signerHashes = activeSignerHashes(info),
            debuggable = app?.let { (it.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 },
            minSdkVersion = app?.minSdkVersion,
        )
    }

    private fun packageFlags(): Int {
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            legacyPackageFlags()
        }
        // GET_META_DATA also makes PackageManager populate applicationInfo for an archive.
        return base or PackageManager.GET_META_DATA
    }

    @Suppress("DEPRECATION")
    private fun legacyPackageFlags(): Int = PackageManager.GET_SIGNATURES

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            legacyVersionCode(info)
        }

    @Suppress("DEPRECATION")
    private fun legacyVersionCode(info: PackageInfo): Long = info.versionCode.toLong()

    /**
     * The signers the APK actually carries. Exact set equality is required later: this project
     * does not ship signing-key rotation, and Android still performs its own lineage validation.
     * Using `apkContentsSigners` (not the history) also prevents dropping one of several co-signers.
     */
    private fun activeSignerHashes(info: PackageInfo): Set<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners ?: return emptySet()
        } else {
            legacySignatures(info)
        }
        return signatures.mapTo(linkedSetOf()) { signature -> sha256(signature.toByteArray()) }
    }

    @Suppress("DEPRECATION")
    private fun legacySignatures(info: PackageInfo): Array<Signature> = info.signatures ?: emptyArray<Signature>()

    private fun install(apk: File, info: NativeRelease, generation: Long) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(apk.length())
        // API 31+ can force the confirmation UI even for an update. Never request a quiet install.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }

        val sessionId = installer.createSession(params)
        // A cancel that landed while the session was being created owns the outcome: abandon this
        // session before it can be written or committed, then let performInstall keep the restored
        // Available state instead of overwriting it with a failure.
        synchronized(installLock) {
            if (installGeneration != generation) {
                abandonSession(sessionId)
                throw InstallCancelledException()
            }
            pendingSessionId = sessionId
            pendingRelease = info
        }
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite(SESSION_ENTRY, 0L, apk.length()).use { output ->
                    apk.inputStream().use { input -> input.copyTo(output) }
                    session.fsync(output)
                }
                requireActiveInstall(generation)
                // targetSdk >= 35 requires a mutable PendingIntent; an implicit intent is rejected
                // too, so the callback names our app-private receiver explicitly. The system fills
                // in EXTRA_STATUS and EXTRA_SESSION_ID, which the receiver checks before acting.
                val callback = Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(installStatusAction)
                val mutability = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callback,
                    PendingIntent.FLAG_UPDATE_CURRENT or mutability,
                )
                synchronized(installLock) {
                    if (installGeneration != generation) throw InstallCancelledException()
                    session.commit(pendingIntent.intentSender)
                    committed = true
                }
            }
        } catch (error: Exception) {
            if (!committed) {
                // Every path that does not hand the session to the system abandons it. Cancellation
                // may have abandoned the open session already, so re-read the generation under the
                // same lock: a stale attempt must not overwrite the Available state cancel restored.
                val cancelled = synchronized(installLock) {
                    val stale = installGeneration != generation
                    abandonSession(sessionId)
                    if (!stale) clearPending()
                    stale || error is InstallCancelledException
                }
                throw if (cancelled) InstallCancelledException() else InstallException()
            }
            // The commit succeeded; the receiver owns the outcome even if close() reported an error.
            Log.w(TAG, "install committed; waiting for callback: ${error.javaClass.simpleName}")
        }
    }

    private fun abandonSession(sessionId: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    private fun clearPending() {
        pendingSessionId = null
        pendingRelease = null
        confirmationTimeout?.cancel()
        confirmationTimeout = null
        _confirmation.value = null
    }

    private fun cleanupStaleUpdateFiles() {
        runCatching {
            File(context.cacheDir, UPDATE_DIRECTORY)
                .listFiles()
                ?.forEach { file -> file.delete() }
        }
    }

    private val installStatusAction: String
        get() = updateInstallStatusAction(context.packageName)

    private fun failureFor(error: Exception, checking: Boolean): Failure = when (error) {
        is CheckHttpException -> Failure.CheckHttp(error.code)
        is DownloadHttpException -> Failure.DownloadHttp(error.code)
        is ReleaseFormatException -> Failure.InvalidReleaseResponse
        is EmptyDownloadException -> Failure.EmptyDownload
        is NotEnoughSpaceException -> Failure.NotEnoughSpace(error.requiredBytes)
        is DamagedDownloadException -> Failure.DamagedDownload
        is DownloadTooLargeException -> Failure.DownloadTooLarge
        is UnsafeInstallException -> Failure.UnsafeInstall(error.reason)
        is InstallException -> Failure.Install
        is IOException -> if (checking) Failure.CheckNetwork else Failure.DownloadNetwork
        else -> if (checking) Failure.CheckNetwork else Failure.DownloadNetwork
    }

    private class CheckHttpException(val code: Int) : IOException()
    private class DownloadHttpException(val code: Int) : IOException()
    private class EmptyDownloadException : IOException()
    private class DamagedDownloadException : IOException()
    private class DownloadTooLargeException : IOException()
    private class NotEnoughSpaceException(val requiredBytes: Long) : IOException()
    private class InstallException : IOException()
    private class InstallCancelledException : IOException()
    private class UnsafeInstallException(val reason: UnsafeInstallReason) : IOException()

    private fun Failure.requiresFreshCheck(): Boolean = when (this) {
        is Failure.CheckHttp,
        Failure.InvalidReleaseResponse,
        Failure.NoCompatibleApk,
        is Failure.CheckNetwork,
        is Failure.UnsafeInstall -> true
        else -> false
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            String.format(Locale.ROOT, "%02x", it.toInt() and 0xff)
        }

    private fun readBounded(source: okio.BufferedSource, maxBytes: Long): String? {
        val buffer = Buffer()
        while (buffer.size <= maxBytes) {
            val read = source.read(buffer, minOf(maxBytes + 1L - buffer.size, READ_CHUNK_BYTES))
            if (read == -1L) break
        }
        return if (buffer.size > maxBytes) null else buffer.readUtf8()
    }

    private companion object {
        const val TAG = "AppUpdateManager"
        const val USER_AGENT = "OpenStreamTV-Android"
        const val GITHUB_API_VERSION = "2022-11-28"
        const val UPDATE_DIRECTORY = "updates"
        const val UPDATE_FILE_NAME = "openstream-native-update.apk"
        const val SESSION_ENTRY = "openstream-native-update"
        const val NO_SESSION_ID = -1
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val READ_CHUNK_BYTES = 8L * 1024L
        const val REQUEST_TIMEOUT_SECONDS = 20L
        const val CONNECT_TIMEOUT_SECONDS = 20L
        const val READ_TIMEOUT_SECONDS = 60L
        const val DOWNLOAD_TIMEOUT_SECONDS = 300L
        const val CONFIRMATION_WINDOW_MS = 120_000L
        const val INSTALL_WATCHDOG_MS = 15 * 60_000L
        val REDIRECT_CODES = 300..399
    }
}
