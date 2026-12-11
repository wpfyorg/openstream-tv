package tv.own.owntv.features.setup

/** The phone-keyboard route is only an adult-profile convenience; profile-less/kids routes hide it. */
internal fun shouldShowPairedPhonePlaylistInput(profileId: Long, isKids: Boolean): Boolean =
    profileId >= 0L && !isKids
