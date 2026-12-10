# Recompanion (Android)

Extracts the ExeFS and RomFS from a Switch `.nsp` dump on the device, using the
`prod.keys` dumped from your own console. This is the first feature of the app;
the recomp catalog and library come later.

## Build and run

1. Install Android Studio.
2. Open this `android` folder as a project and let it sync (it downloads Gradle and the Android SDK pieces it needs).
3. Plug in a phone with USB debugging on, or start an emulator, and press Run.

Unit tests for the extractor: run `NspExtractorTest` from Android Studio. They use
small fake NSPs in `app/src/test/resources`, regenerated with:

    node test/selftest.js --make-fixtures android/app/src/test/resources

## Catalog

The Browse tab lists ports from `catalog.json`:

- `../catalog/sources.json` is the hand-maintained list of projects (name, platform, GitHub repository).
- `node tools/build-catalog.js` adds each project's latest release from the GitHub API and writes
  `../catalog/catalog.json`, plus a bundled copy in `app/src/main/assets/` for offline use.
- `../.github/workflows/catalog.yml` reruns that script every six hours once this lives in a GitHub repository.
- Set `Config.CATALOG_URL` to the raw URL of `catalog/catalog.json` in that repository. While it is blank,
  the app only shows the bundled copy.

The app downloads APKs only from `https://github.com/` release URLs and installs them through Android's
own installer. Catalog code: `catalog/Catalog.kt`, `catalog/Installer.kt`, `CatalogViewModel.kt`, `CatalogScreen.kt`.

## Layout

- `core/NspExtractor.kt` - the format and crypto code. No Android imports.
- `data/Storage.kt` - reading the picked NSP, writing to app storage or a picked folder, free-space checks.
- `ExtractionService.kt` - runs the extraction in the foreground with a progress notification.
- `MainViewModel.kt`, `MainActivity.kt` - the screen and the storage prompts.

## Storage behaviour

- Before anything is written, the app reads the NSP's file tables, so it knows the exact size and file count.
- It refuses to start if the destination doesn't have that much free (plus a 100 MB margin), and warns if less than 1 GB would be left.
- "App storage" is `Android/data/com.recompanion.app/files/extracted`. It needs no permission and is removed on uninstall.
- A cancelled or failed extraction into app storage is cleaned up. In a user-picked folder the partial files stay, and the app says so.

## Controller support

The whole app works with a gamepad or D-pad: D-pad / left stick moves the highlight,
**A** selects, **B** goes back, **L1 / R1** switch tabs.

## Update notifications

Off by default. Turn on "Tell me when an installed port has an update" in My Library and the
app checks the catalog about every 12 hours (WorkManager, online only) and posts one
notification per new release of a port you installed through the app. It never downloads or
installs anything by itself.
