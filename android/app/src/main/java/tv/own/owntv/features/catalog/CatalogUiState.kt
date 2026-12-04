package tv.own.owntv.features.catalog

import java.time.LocalDate
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/** How far a catalogue or guide read has got. Absence of data is never inferred from [IDLE]. */
internal enum class CatalogLoad { IDLE, LOADING, READY, UNAVAILABLE, FAILED }

/**
 * Everything the native channels/guide UI renders for the active provider. This is the only shape
 * the Compose layer sees: no session, credential, account identifier or raw provider error crosses
 * this boundary.
 */
internal data class CatalogUiState(
    val activeProvider: ProviderId? = null,
    val revision: Long = 0,
    val day: LocalDate = LocalDate.now(),
    val channels: List<ProviderChannel> = emptyList(),
    val programmes: List<ProviderProgramme> = emptyList(),
    val channelsLoad: CatalogLoad = CatalogLoad.IDLE,
    val guideLoad: CatalogLoad = CatalogLoad.IDLE,
)
