package tv.own.owntv.providers.transfer

import java.io.IOException
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderInstallationIds
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionMutation
import tv.own.owntv.providers.ProviderTransferSessionRead
import tv.own.owntv.providers.jiotvplus.JioTvPlusDevice

/** One session the current installation can offer for export. Never carries a credential. */
data class TransferExportCandidate(
    val provider: ProviderId,
    val expiresAtEpochMillis: Long?,
)

enum class TransferExportUnavailable { SIGNED_OUT, EXPIRED, INCOMPLETE, INVALID_DATA }

data class TransferExportDiscovery(
    val candidates: List<TransferExportCandidate>,
    val unavailable: Map<ProviderId, TransferExportUnavailable>,
)

/** A decrypted file's credential-free preview. */
data class TransferPreviewCandidate(
    val provider: ProviderId,
    val expiresAtEpochMillis: Long?,
    val replacesExisting: Boolean,
    val expired: Boolean,
)

data class TransferPreview(
    val candidates: List<TransferPreviewCandidate>,
)

/**
 * Maps between the shared encrypted transfer format and the Android session boundary.
 *
 * Export strips installation identity (`deviceId`, `deviceAndroidId`, device model) because it
 * belongs to the exporting app installation. Import binds each portable token set to *this*
 * installation's identity, then commits all selected sessions in one manager write. The provider
 * still decides whether it accepts the transferred tokens; a rejection follows the existing
 * playback/refresh failure path and requires a real sign-in.
 */
class ProviderLoginTransferService(
    private val manager: ProviderSessionManager,
    private val installationIds: ProviderInstallationIds,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun exportCandidates(): TransferExportDiscovery {
        val sessions = transferSessions(SUPPORTED_PROVIDERS.toSet())
        val now = checkedNow()
        val candidates = mutableListOf<TransferExportCandidate>()
        val unavailable = mutableMapOf<ProviderId, TransferExportUnavailable>()
        SUPPORTED_PROVIDERS.forEach { provider ->
            val session = sessions[provider]
            if (session == null) {
                unavailable[provider] = TransferExportUnavailable.SIGNED_OUT
            } else if (session.isExpiredAt(now)) {
                unavailable[provider] = TransferExportUnavailable.EXPIRED
            } else {
                try {
                    transferSession(session)
                    candidates += TransferExportCandidate(provider, session.expiresAtEpochMillis)
                } catch (error: TransferException) {
                    unavailable[provider] = when (error.failure) {
                        TransferFailure.NON_PORTABLE_SESSION -> TransferExportUnavailable.INCOMPLETE
                        TransferFailure.INVALID_SESSION -> TransferExportUnavailable.INVALID_DATA
                        else -> throw error
                    }
                }
            }
        }
        return TransferExportDiscovery(candidates, unavailable)
    }

    suspend fun export(selected: Set<ProviderId>, passphrase: CharArray): ByteArray {
        if (selected.any { it !in SUPPORTED_PROVIDERS }) {
            throw TransferException(TransferFailure.UNSUPPORTED_PROVIDER)
        }
        val providers = selected.toSet()
        if (providers.isEmpty()) throw TransferException(TransferFailure.NO_SESSIONS)
        val snapshot = transferSessions(providers)
        val selectedSessions = SUPPORTED_PROVIDERS.filter { it in providers }.map { provider ->
            snapshot[provider] ?: throw TransferException(TransferFailure.NON_PORTABLE_SESSION)
        }
        // Session reads may suspend. Use one instant after they finish for all expiry decisions.
        val now = checkedNow()
        val sessions = selectedSessions.map { session ->
            if (session.isExpiredAt(now)) throw TransferException(TransferFailure.EXPIRED_SESSION)
            transferSession(session)
        }
        val document = TransferDocument(now / 1000L, sessions)
        return ProviderLoginTransferCrypto.encrypt(document, passphrase)
    }

    suspend fun preview(file: ByteArray, passphrase: CharArray): TransferPreview {
        val document = ProviderLoginTransferCrypto.decrypt(file, passphrase)
        // Resolve occupancy first: manager reads may suspend, so expiry must be judged at the
        // single instant after all destination state has been observed.
        val destination = transferSessions(document.sessions.map { androidProvider(it.provider) }.toSet())
        val now = checkedNow()
        val candidates = document.sessions.map { session ->
            val provider = androidProvider(session.provider)
            TransferPreviewCandidate(
                provider = provider,
                expiresAtEpochMillis = session.expiresAtEpochMillis,
                replacesExisting = provider in destination,
                expired = session.isExpiredAt(now),
            )
        }
        return TransferPreview(candidates)
    }

    suspend fun import(
        file: ByteArray,
        passphrase: CharArray,
        selected: Set<ProviderId>,
    ): ProviderSessionMutation {
        val document = ProviderLoginTransferCrypto.decrypt(file, passphrase)
        if (selected.any { it !in SUPPORTED_PROVIDERS }) {
            throw TransferException(TransferFailure.UNSUPPORTED_PROVIDER)
        }
        val providers = selected.toSet()
        if (providers.isEmpty()) throw TransferException(TransferFailure.NO_SESSIONS)
        val destination = transferSessions(providers)
        val now = checkedNow()
        // Resolve every required device identity before constructing or committing any part of the
        // batch. The usual adapters may use process-only ids during storage trouble, but transfer
        // must bind imported credentials to identities confirmed in the durable installation file.
        val durableIds: Map<ProviderId, String> = try {
            buildMap<ProviderId, String> {
                if (ProviderId.JIOTV in providers) {
                    put(ProviderId.JIOTV, installationIds.requireJioTvDeviceId())
                }
                if (ProviderId.JIOTV_PLUS in providers) {
                    put(ProviderId.JIOTV_PLUS, installationIds.requireJioTvPlusAndroidId())
                }
            }
        } catch (_: IOException) {
            throw TransferException(TransferFailure.INSTALLATION_ID_UNAVAILABLE)
        } catch (_: SecurityException) {
            throw TransferException(TransferFailure.INSTALLATION_ID_UNAVAILABLE)
        }
        val sessions = mutableListOf<ProviderSession>()
        for (provider in SUPPORTED_PROVIDERS) {
            if (provider !in providers) continue
            val transfer = document.session(transferProvider(provider))
                ?: throw TransferException(TransferFailure.INVALID_SESSION)
            if (transfer.isExpiredAt(now)) throw TransferException(TransferFailure.EXPIRED_SESSION)
            transfer.requireComplete()
            if (destination[provider] != null) {
                throw TransferException(TransferFailure.EXISTING_SESSION)
            }
            sessions += localSession(transfer, now, durableIds)
        }
        return when (val result = manager.importSessions(sessions, nowEpochMillis = clock)) {
            is ProviderSessionMutation.Rejected -> {
                when (result.failure) {
                    tv.own.owntv.providers.ProviderSessionMutationFailure.EXPIRED_SESSION ->
                        throw TransferException(TransferFailure.EXPIRED_SESSION)
                    tv.own.owntv.providers.ProviderSessionMutationFailure.INVALID_CLOCK ->
                        throw TransferException(TransferFailure.INVALID_CLOCK)
                    else -> Unit
                }
                result
            }
            is ProviderSessionMutation.Applied -> result
        }
    }

    private suspend fun transferSessions(
        providers: Set<ProviderId>,
    ): Map<ProviderId, ProviderSession> = when (val read = manager.readSessionsForTransfer(providers)) {
        is ProviderTransferSessionRead.Loaded -> read.sessions
        is ProviderTransferSessionRead.Unreadable -> throw TransferException(TransferFailure.STORE_READ)
    }

    private fun checkedNow(): Long = clock().also {
        if (it < 0L) throw TransferException(TransferFailure.INVALID_CLOCK)
    }

    private fun transferSession(session: ProviderSession): TransferSession {
        val provider = transferProvider(session.provider)
        if (provider.requiredKeys.any { session.credentials.value(it).isNullOrEmpty() }) {
            throw TransferException(TransferFailure.NON_PORTABLE_SESSION)
        }
        return TransferSession(
            provider = provider,
            issuedAtEpochMillis = session.issuedAtEpochMillis,
            expiresAtEpochMillis = session.expiresAtEpochMillis,
            credentials = session.credentials.asMap().filterKeys { it in provider.credentialKeys },
        )
    }

    private fun localSession(
        transfer: TransferSession,
        now: Long,
        durableIds: Map<ProviderId, String>,
    ): ProviderSession {
        val provider = androidProvider(transfer.provider)
        val credentials = when (transfer.provider) {
            TransferProvider.JIOTV -> buildMap {
                putAll(transfer.credentials.filterKeys { it in TransferProvider.JIOTV.credentialKeys })
                // Bind the transferred account tokens to this installation's own identity. Never
                // copy the exporting device's id or the OS/Keystore material behind it.
                put("deviceId", durableIds.getValue(provider))
            }
            TransferProvider.JIOTV_PLUS -> {
                val device = JioTvPlusDevice(androidId = durableIds.getValue(provider))
                buildMap {
                    putAll(
                        transfer.credentials.filterKeys {
                            it in TransferProvider.JIOTV_PLUS.credentialKeys
                        },
                    )
                    put("deviceAndroidId", device.androidId)
                    put("deviceModel", device.model)
                    put("deviceManufacturer", device.manufacturer)
                    put("deviceOsVersion", device.osVersion)
                }
            }
        }
        val accountId = when (transfer.provider) {
            TransferProvider.JIOTV -> transfer.value("crm")
            TransferProvider.JIOTV_PLUS -> transfer.value("subscriberId")
        }
        return ProviderSession(
            provider = provider,
            credentials = ProviderCredentials.of(credentials),
            account = accountId?.takeIf { it.isNotBlank() }?.let { ProviderAccount(it) },
            issuedAtEpochMillis = transfer.issuedAtEpochMillis.coerceAtMost(now),
            expiresAtEpochMillis = transfer.expiresAtEpochMillis,
        )
    }

    private fun transferProvider(provider: ProviderId): TransferProvider = when (provider) {
        ProviderId.JIOTV -> TransferProvider.JIOTV
        ProviderId.JIOTV_PLUS -> TransferProvider.JIOTV_PLUS
        else -> throw TransferException(TransferFailure.UNSUPPORTED_PROVIDER)
    }

    private fun androidProvider(provider: TransferProvider): ProviderId = when (provider) {
        TransferProvider.JIOTV -> ProviderId.JIOTV
        TransferProvider.JIOTV_PLUS -> ProviderId.JIOTV_PLUS
    }

    companion object {
        val SUPPORTED_PROVIDERS = listOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS)
    }
}
