package tv.own.owntv.providers

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Why a snapshot could not be decoded. The exception carries the reason name and nothing else. */
enum class SessionCodecFailure {
    MALFORMED_JSON,
    UNSUPPORTED_VERSION,
    UNKNOWN_PROVIDER,
    DUPLICATE_SESSION,
    INVALID_SESSION,
    ACTIVE_PROVIDER_WITHOUT_SESSION,
}

/**
 * Raised for any stored snapshot the boundary refuses to trust. The message is the failure name
 * only and no cause is retained: JSON parsers echo the offending text in their messages, and a
 * diagnostic must never be able to leak stored credentials.
 */
class SessionCodecException(val failure: SessionCodecFailure) : Exception(failure.name)

/**
 * Encodes/decodes [ProviderSessionSnapshot] as JSON — the plaintext that authenticated
 * encryption then protects. Strict on decode: an unknown provider, a duplicated session or an
 * active pointer without a session is corruption, not something to repair silently, and decoding
 * never logs what it rejected.
 */
internal object ProviderSessionCodec {

    private const val VERSION = 1

    private const val KEY_VERSION = "version"
    private const val KEY_ACTIVE_PROVIDER = "activeProvider"
    private const val KEY_SESSIONS = "sessions"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_ID = "id"
    private const val KEY_LABEL = "label"
    private const val KEY_CREDENTIALS = "credentials"
    private const val KEY_ISSUED_AT = "issuedAtEpochMillis"
    private const val KEY_EXPIRES_AT = "expiresAtEpochMillis"

    fun encode(snapshot: ProviderSessionSnapshot): String {
        val root = JSONObject()
        root.put(KEY_VERSION, VERSION)
        root.put(KEY_ACTIVE_PROVIDER, snapshot.activeProvider?.wireId ?: JSONObject.NULL)
        val sessions = JSONArray()
        snapshot.sessions.values.sortedBy { it.provider.ordinal }.forEach { session ->
            val node = JSONObject()
            node.put(KEY_PROVIDER, session.provider.wireId)
            session.account?.let { account ->
                val accountNode = JSONObject()
                accountNode.put(KEY_ID, account.id)
                account.label?.let { accountNode.put(KEY_LABEL, it) }
                node.put(KEY_ACCOUNT, accountNode)
            }
            node.put(KEY_ISSUED_AT, session.issuedAtEpochMillis)
            session.expiresAtEpochMillis?.let { node.put(KEY_EXPIRES_AT, it) }
            val credentials = JSONObject()
            session.credentials.asMap().forEach { (key, value) -> credentials.put(key, value) }
            node.put(KEY_CREDENTIALS, credentials)
            sessions.put(node)
        }
        root.put(KEY_SESSIONS, sessions)
        return root.toString()
    }

    fun decode(text: String): ProviderSessionSnapshot = try {
        decodeSnapshot(JSONObject(text))
    } catch (e: SessionCodecException) {
        throw e
    } catch (_: JSONException) {
        throw SessionCodecException(SessionCodecFailure.MALFORMED_JSON)
    } catch (_: IllegalArgumentException) {
        throw SessionCodecException(SessionCodecFailure.INVALID_SESSION)
    }

    private fun decodeSnapshot(root: JSONObject): ProviderSessionSnapshot {
        if (root.optInt(KEY_VERSION, Int.MIN_VALUE) != VERSION) {
            throw SessionCodecException(SessionCodecFailure.UNSUPPORTED_VERSION)
        }
        val activeProvider = if (root.isNull(KEY_ACTIVE_PROVIDER)) {
            null
        } else {
            ProviderId.fromWireId(root.getString(KEY_ACTIVE_PROVIDER))
                ?: throw SessionCodecException(SessionCodecFailure.UNKNOWN_PROVIDER)
        }
        val array = root.getJSONArray(KEY_SESSIONS)
        val sessions = LinkedHashMap<ProviderId, ProviderSession>()
        for (index in 0 until array.length()) {
            val node = array.getJSONObject(index)
            val provider = ProviderId.fromWireId(node.getString(KEY_PROVIDER))
                ?: throw SessionCodecException(SessionCodecFailure.UNKNOWN_PROVIDER)
            if (sessions.containsKey(provider)) {
                throw SessionCodecException(SessionCodecFailure.DUPLICATE_SESSION)
            }
            val credentialsNode = node.getJSONObject(KEY_CREDENTIALS)
            val credentials = HashMap<String, String>()
            val keys = credentialsNode.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = credentialsNode.opt(key)
                if (value !is String) {
                    throw SessionCodecException(SessionCodecFailure.INVALID_SESSION)
                }
                credentials[key] = value
            }
            val account = node.optJSONObject(KEY_ACCOUNT)?.let { accountNode ->
                val id = accountNode.getString(KEY_ID)
                val label = if (accountNode.isNull(KEY_LABEL)) {
                    null
                } else {
                    accountNode.getString(KEY_LABEL).takeIf { it.isNotEmpty() }
                }
                ProviderAccount(id, label)
            }
            val issuedAt = node.getLong(KEY_ISSUED_AT)
            val expiresAt = if (node.isNull(KEY_EXPIRES_AT) || !node.has(KEY_EXPIRES_AT)) {
                null
            } else {
                node.getLong(KEY_EXPIRES_AT)
            }
            sessions[provider] = ProviderSession(
                provider = provider,
                credentials = ProviderCredentials.of(credentials),
                account = account,
                issuedAtEpochMillis = issuedAt,
                expiresAtEpochMillis = expiresAt,
            )
        }
        return try {
            ProviderSessionSnapshot(activeProvider, sessions)
        } catch (e: IllegalArgumentException) {
            throw SessionCodecException(SessionCodecFailure.ACTIVE_PROVIDER_WITHOUT_SESSION)
        }
    }
}
