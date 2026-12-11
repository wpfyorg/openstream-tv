package tv.own.owntv.features.addons

import android.content.Context
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.core.settings.EpgRefresh

internal data class AddonGuideSubscription(
    val key: AddonPresetKey,
    val name: String,
    val url: String,
    val refresh: EpgRefresh,
    val authorization: String = UUID.randomUUID().toString(),
)

/** Only the explicit opt-in URL from a reviewed publication is retained; no account or provider data. */
internal class AddonPresetGuideSubscriptions(context: Context) {
    private val local = context.getSharedPreferences("addon-guide-presets", Context.MODE_PRIVATE)
    private val legacy = context.getSharedPreferences("addon-guide-selections", Context.MODE_PRIVATE)

    fun getAll(): List<AddonGuideSubscription> = local.all.entries.mapNotNull { (key, value) ->
        val scoped = key.keyFromPreference() ?: return@mapNotNull null
        val text = value as? String ?: return@mapNotNull null
        decode(scoped, text)
    }.sortedWith(compareBy({ it.key.profile }, { it.key.preset }))

    fun put(value: AddonGuideSubscription): Boolean {
        val text = JSONObject()
            .put("name", value.name)
            .put("url", value.url)
            .put("refresh", value.refresh.serialize())
            .put("authorization", value.authorization)
            .toString()
        if (text.length > MAX_RECORD_CHARS) return false
        // A failed commit updates SharedPreferences' in-process map. Roll it back before
        // any later edit can persist that unacknowledged opt-in.
        val key = value.key.preferenceKey()
        val previous = local.getString(key, null)
        if (local.edit().putString(key, text).commit()) return true
        local.edit().putString(key, previous).commit()
        return false
    }

    fun remove(key: AddonPresetKey): Boolean {
        val id = key.preferenceKey()
        val tombstone = revokedKey(key)
        val wasRevoked = local.getBoolean(tombstone, false)
        val previous = local.getString(id, null)
        if (local.edit().remove(id).putBoolean(tombstone, true).commit()) return true
        local.edit().putString(id, previous).putBoolean(tombstone, wasRevoked).commit()
        return false
    }

    fun isRevoked(key: AddonPresetKey): Boolean = local.getBoolean(revokedKey(key), false)
    private fun revokedKey(key: AddonPresetKey) = "revoked:${key.preferenceKey()}"

    /** v1 had only a profile + preset -> negative standalone Room source ID. */
    fun legacyLinks(): Map<AddonPresetKey, Long> = legacy.all.entries.mapNotNull { (name, value) ->
        val key = name.keyFromPreference() ?: return@mapNotNull null
        val id = (value as? Long)?.takeIf { it < 0 } ?: return@mapNotNull null
        key to id
    }.toMap()

    fun retireLegacy(key: AddonPresetKey) {
        legacy.edit().remove(key.preferenceKey()).commit()
    }

    private fun String.keyFromPreference(): AddonPresetKey? {
        val separator = indexOf(':')
        if (separator < 1) return null
        val profile = substring(0, separator).toLongOrNull() ?: return null
        return try { AddonPresetKey(profile, substring(separator + 1)) } catch (_: IllegalArgumentException) { null }
    }

    private fun AddonPresetKey.preferenceKey() = "$profile:$preset"

    private companion object { const val MAX_RECORD_CHARS = 4_096 }

    private fun decode(key: AddonPresetKey, text: String): AddonGuideSubscription? {
        // Canonical percent-encoding can expand a valid Unicode URL; accept the bounded
        // canonical JSON record that `put` emits rather than losing consent after restart.
        if (text.length > MAX_RECORD_CHARS) return null
        return try {
            val json = JSONObject(text)
            val url = json.getString("url").toHttpUrlOrNull() ?: return null
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
            val name = json.getString("name")
            require(name.isNotBlank() && name.length <= 100 && name.none { it.isISOControl() })
            val auth = UUID.fromString(json.getString("authorization")).toString()
            AddonGuideSubscription(key, name, url.toString(), EpgRefresh.parse(json.getString("refresh")), auth)
        } catch (_: IllegalArgumentException) { null } catch (_: JSONException) { null }
    }
}
