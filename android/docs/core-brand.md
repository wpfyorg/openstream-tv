# OpenStream TV branding of dependency strings

The Android app uses upstream OwnTV Core. Its internal resource IDs, data paths and compatibility
file names are not the application's branding. The app's `openstream_core_brand.xml` resources
override visible brand text inherited from that dependency, including localized dialogs such as
**Exit OpenStream TV?**. The about screen credits OwnTV and the upstream authors.

After changing the pinned `tv.own.owntv:core` version, regenerate the localized overrides from
the resolved AAR, then verify that no older overlay is left behind:

```sh
cd android
python3 tools/i18n/override_core_brand.py /path/to/core.aar
python3 tools/i18n/override_core_brand.py --check /path/to/core.aar
```

Maintain app-specific copy in normal resources; the generator skips keys already supplied by the app,
does not rewrite URLs or legacy filenames, and preserves the dependency's translations and format arguments.
