# Recompanion

An Android companion app for native game ports (recompilations, decompilations and
source ports), plus a tool for unpacking your own Switch dumps.

- **Browse**: a catalog of Android ports, each linking to its project's own GitHub release.
  Download, install and keep track of them in one place.
- **Convert NSP**: extract the ExeFS and RomFS from an `.nsp` dump of a game you own,
  using the `prod.keys` dumped from your own console.

Recompanion does not include, host or download game files or console keys. Every port
needs your own copy of the original game.

## What's here

| Path | What it is |
| --- | --- |
| `android/` | The Android app. See `android/README.md` to build it. |
| `catalog/sources.json` | The hand-maintained list of ports. |
| `catalog/catalog.json` | Generated: the list plus each project's latest release. The app downloads this file. |
| `tools/build-catalog.js` | Builds `catalog.json` from the GitHub API. |
| `.github/workflows/catalog.yml` | Reruns the builder every six hours. |
| `nsp-extract.js` | The same NSP extractor as a Node.js command-line tool for PC. |
| `nsp-extract-gui.ps1`, `NSP Extractor.bat` | A Windows window for the PC tool. |
| `test/selftest.js` | Self-test for the PC tool; also generates the Android test fixtures. |

## Adding a port to the catalog

Add an entry to `catalog/sources.json` with its name, platform and GitHub repository.
Only list projects whose releases ship without game data. The workflow picks it up on the next run.

## Credits

The initial project list was seeded from the community
[Obtainium-Recomp-Decomp](https://codeberg.org/BBoi34/Obtainium-Recomp-Decomp) list.
Each port belongs to its own developers.
