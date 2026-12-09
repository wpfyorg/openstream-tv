package tv.own.owntv.providers.jiotv

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp

/** A user's catalogue view. ALL is deliberately a view choice, never an authorization override. */
internal enum class JioTvChannelView { AVAILABLE, ALL }

/** Derived, positive-only evidence; no provider payload or credentials are retained. */
internal data class JioTvPlanEvidence(
    val accountKey: String,
    val channelIds: Set<String>,
    val validUntilEpochMillis: Long,
)

/** Pure active-package parser shared by the reader and deterministic offline tests. */
internal data class ParsedJioTvPlans(val channelIds: Set<String>, val nextBoundaryEpochMillis: Long?)

internal object JioTvPlanParser {
    fun parse(body: String, nowEpochMillis: Long): ParsedJioTvPlans? { return try {
        val root = JSONObject(body)
        // Missing PackageInfo means the response is unknown, not a valid base-plan result.
        val packages = root.optJSONArray("PackageInfo") ?: return null
        val nowSeconds = nowEpochMillis / 1000L
        var nextBoundary: Long? = null
        val ids = LinkedHashSet<String>()
        for (index in 0 until packages.length()) {
            val row = packages.optJSONObject(index) ?: return null
            val active = row.opt("isactive")
            if (active != null && active !is Boolean) return null
            if (active == false) continue
            val start = epochSeconds(row.opt("subscriptionstart")) ?: return null
            val end = epochSeconds(row.opt("subscriptionend")) ?: return null
            if (end <= start || end >= 10_000_000_000L) continue
            if (start > nowSeconds) { nextBoundary = minOf(nextBoundary ?: start * 1000, start * 1000); continue }
            if (nowSeconds >= end) continue
            val endMillis = runCatching { Math.multiplyExact(end, 1000L) }.getOrNull()
            if (endMillis != null) nextBoundary = minOf(nextBoundary ?: endMillis, endMillis)
            val channels = row.optJSONObject("packageDetail")?.optJSONArray("channels") ?: return null
            for (channelIndex in 0 until channels.length()) {
                val id = channels.optJSONObject(channelIndex)?.opt("id")
                val canonical = when (id) {
                    is String -> id.trim()
                    is Number -> id.toString()
                    else -> ""
                }
                if (isPublicChannelId(canonical)) ids += canonical
            }
        }
        ParsedJioTvPlans(ids, nextBoundary)
    } catch (_: JSONException) {
        null
    } }

    private fun epochSeconds(value: Any?): Long? = when (value) {
        is Number -> value.toLong().takeIf { it >= 0 }
        is String -> value.trim().toLongOrNull()?.takeIf { it >= 0 }
        else -> null
    }
}

/**
 * Account-isolated, bounded derived evidence and saved view preferences. Account identity is
 * represented only by a SHA-256 digest; raw credentials and the upstream plan body are never saved.
 */
internal class JioTvAvailabilityStore(openPreferences: () -> SharedPreferences) {
    private val prefs by lazy(openPreferences)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun accountKey(session: ProviderSession): String {
        val parts = listOf(session.credentials.value("crm").orEmpty(), session.credentials.value("uniqueId").orEmpty())
        if (parts.all(String::isBlank)) return ""
        val identity = parts.joinToString("|") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256")
            .digest(identity.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun evidence(accountKey: String, nowEpochMillis: Long): JioTvPlanEvidence? {
        if (accountKey.isBlank()) return null
        val prefix = "evidence:$accountKey:"
        val validUntil = prefs.getLong(prefix + "until", 0L)
        if (validUntil <= nowEpochMillis) return null
        val ids = prefs.getString(prefix + "ids", null)?.split(',')
            ?.map(String::trim)?.filter(String::isNotEmpty)?.toSet() ?: return null
        return JioTvPlanEvidence(accountKey, ids, validUntil)
    }

    fun saveEvidence(evidence: JioTvPlanEvidence) {
        if (evidence.accountKey.isBlank()) return
        val prefix = "evidence:${evidence.accountKey}:"
        prefs.edit()
            .putString(prefix + "ids", evidence.channelIds.sorted().joinToString(","))
            .putLong(prefix + "until", evidence.validUntilEpochMillis)
            .apply()
        _revision.value++
    }

    @Synchronized fun record(session: ProviderSession, id: String, issued: Boolean) {
        val account = accountKey(session)
        if (account.isEmpty() || !isPublicChannelId(id)) return
        val key = "observed:$account"
        val t = System.currentTimeMillis()
        val obj = readObservations(key)
        val old = obj.optLong(id, 0)
        if ((old > 0) == issued && t - kotlin.math.abs(old) in 0 until 300_000L) return
        obj.keys().asSequence().toList().forEach { if (!fresh(obj.optLong(it), t)) obj.remove(it) }
        if (obj.length() >= 2048 && !obj.has(id)) obj.keys().asSequence().minByOrNull { kotlin.math.abs(obj.optLong(it)) }?.let(obj::remove)
        obj.put(id, if (issued) t else -t)
        prefs.edit().putString(key, obj.toString()).apply()
        _revision.value++
    }

    private fun readObservations(key: String) = try { JSONObject(prefs.getString(key, null) ?: "{}") } catch (_: JSONException) { JSONObject() }
    private fun fresh(at: Long, now: Long) = at != 0L && now - kotlin.math.abs(at) in 0 until (if (at > 0) 86_400_000L else 900_000L)

    fun snapshot(account: String, profile: Long, source: Long, now: Long): JioTvBrowseView {
        val positive = evidence(account, now)?.channelIds.orEmpty().toMutableSet()
        val refused = mutableSetOf<String>()
        val obj = readObservations("observed:$account")
        obj.keys().forEach { id -> val at = obj.optLong(id)
            if (fresh(at, now)) { if (at > 0) positive.add(id) else refused.add(id) }
        }
        positive.removeAll(refused)
        return JioTvBrowseView(account, profile, source, view(account,profile,source), positive, refused)
    }

    fun view(accountKey: String, profileId: Long, sourceId: Long): JioTvChannelView {
        if (accountKey.isBlank()) return JioTvChannelView.ALL
        val saved = prefs.getString(viewKey(accountKey, profileId, sourceId), null)
            ?.let { runCatching { JioTvChannelView.valueOf(it) }.getOrNull() }
        return saved ?: JioTvChannelView.AVAILABLE
    }

    fun setView(accountKey: String, profileId: Long, sourceId: Long, view: JioTvChannelView) {
        if (accountKey.isBlank()) return
        prefs.edit().putString(viewKey(accountKey, profileId, sourceId), view.name).apply()
        _revision.value++
    }

    private fun viewKey(account: String, profile: Long, source: Long) = "view:$account:$profile:$source"

    companion object {
        const val EVIDENCE_TTL_MILLIS = 10 * 60 * 1000L
        private const val PREFS_NAME = "jiotv-channel-availability"

        fun forApp(context: Context): JioTvAvailabilityStore =
            JioTvAvailabilityStore { context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    }
}

internal fun isPublicChannelId(id: String) = id.length in 1..12 && id.all { it in '0'..'9' }

internal data class JioTvBrowseView(val account: String, val profile: Long, val source: Long, val view: JioTvChannelView, val positive: Set<String>, val refused: Set<String>) {
    fun includes(rowSource: Long, remoteId: String?) = rowSource != source || view == JioTvChannelView.ALL ||
        (remoteId !in refused && (positive.isEmpty() || remoteId in positive))
}

/** Fetches only the vetted plans endpoint and stores a positive-only derived snapshot. */
internal class JioTvPlanReader(
    private val http: CatalogHttp,
    val store: JioTvAvailabilityStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val gate = Mutex()
    suspend fun refresh(session: ProviderSession): JioTvPlanEvidence? = gate.withLock { fetch(session) }

    private suspend fun fetch(session: ProviderSession): JioTvPlanEvidence? {
        val account = store.accountKey(session)
        if (account.isBlank()) return null
        val now = nowMillis()
        store.evidence(account, now)?.let { return it }
        val credentials = session.credentials
        val request = Request.Builder()
            .url(PLANS_URL)
            .header("User-Agent", "okhttp/4.12.0")
            .header("Accept", "application/json")
            .header("devicetype", "phone")
            .header("os", "android")
            .header("versionCode", "422")
            .apply {
                credentials.value("accessToken")?.takeIf(String::isNotBlank)?.let { header("accesstoken", it) }
                credentials.value("uniqueId")?.takeIf(String::isNotBlank)?.let { header("uniqueId", it) }
            }
            .build()
        val parsed = try {
            JioTvPlanParser.parse(http.read(request), now) ?: return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val ttlUntil = now + JioTvAvailabilityStore.EVIDENCE_TTL_MILLIS
        val validUntil = parsed.nextBoundaryEpochMillis?.let { minOf(ttlUntil, it) } ?: ttlUntil
        val evidence = JioTvPlanEvidence(account, parsed.channelIds, validUntil)
        store.saveEvidence(evidence)
        return evidence
    }

    private companion object {
        const val PLANS_URL = "https://jiotvapi.media.jio.com/userservice/apis/v1/plans"
    }
}
