package tv.own.owntv.features.update

/** Pure gate for the once-per-launch automatic check; the manual dialog always checks when opened. */
internal object UpdateCheckPolicy {
    fun shouldStartStartupCheck(
        enabled: Boolean,
        alreadyCheckedThisSession: Boolean,
        statusCardVisible: Boolean,
    ): Boolean = enabled && !alreadyCheckedThisSession && !statusCardVisible
}
