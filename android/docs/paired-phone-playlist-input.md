# Typing a playlist URL from a paired phone

In **Settings → Playlists → Add a source**, an adult profile can choose **Type from paired phone**. This opens the existing manual-source form as M3U and focuses its URL field using Android's normal input connection/IME. If the Android TV device and its paired remote app support remote keyboard entry, the phone may offer typing there. This is platform/device behavior, not a LAN web form and not guaranteed for every set-top box or keyboard app. No companion HTTP listener is started.

The URL remains a Compose in-memory draft until the viewer explicitly presses **Start Import**. It is not added to saved-instance state, emitted as a hint, or logged by this route. The existing import flow validates and imports it. Other existing source credentials remain editable through the ordinary manual Xtream/Stalker form, whose focused fields use the Android IME; this shortcut specifically opens M3U URL entry.

This entry is hidden when there is no active profile or when the active profile is a kids profile, and Settings remains subject to the app's existing settings-lock gate. The imported source itself is handled by the existing source storage/backup behavior. Do not enter secrets into any untrusted keyboard/remote app; users should verify their paired device and keyboard before typing credentials.

Synthetic policy tests cover adult/kids visibility. A paired-device test is still required on compatible Android TV hardware and its actual phone remote app to verify that focusing the URL field surfaces phone typing, that input reaches the field, and that Start Import remains an explicit action. No universal keyboard support is claimed.
