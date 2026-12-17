# Submitting DroidAmp to F-Droid

DroidAmp is prepped for **F-Droid Reproducible Builds** under **GPL-3.0-or-later** with:
- Canonical `LICENSE` in the repository root.
- `dependenciesInfo { includeInApk = false; includeInBundle = false }` and `buildTypes.release { vcsInfo { include = false } }` in [`app/build.gradle.kts`](app/build.gradle.kts) (excluding Google Play signing-block dependency metadata and local `META-INF/version-control-info.textproto` git metadata for bit-for-bit reproducibility).
- Deterministic R8 minification & resource shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`) with [`app/proguard-rules.pro`](app/proguard-rules.pro).
- Conditional upstream release signing (`DROIDAMP_KEYSTORE_PATH` env var or external `~/.config/droidamp-signing/signing.properties`, absent on F-Droid builders so F-Droid builds unsigned and reproduces the upstream GitHub Release APK byte-for-byte via `Binaries:` + `AllowedAPKSigningKeys:`).
- Strictly offline merged debug & release manifests (zero `INTERNET`, `ACCESS_NETWORK_STATE`, `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, or `BLUETOOTH*` permissions).
- Complete Fastlane store metadata under `fastlane/metadata/android/en-US/`.
- Pre-filled `fdroiddata` recipe committed at [`metadata/com.droidamp.player.yml`](metadata/com.droidamp.player.yml).

## Upstream Release Signing Fingerprint

- Certificate SHA-256 (lowercase hex for `AllowedAPKSigningKeys`):
  `b248de68bc47fa52d1c8ed0f00652860cb613e96aee4d02def104f6b7b3f2ebf`

## `fdroiddata` Metadata (`metadata/com.droidamp.player.yml`)

Fork `https://gitlab.com/fdroid/fdroiddata`, copy [`metadata/com.droidamp.player.yml`](metadata/com.droidamp.player.yml) to `metadata/com.droidamp.player.yml`, and open a Merge Request:

```yaml
Categories:
  - Multimedia
License: GPL-3.0-or-later
SourceCode: https://github.com/microtower00/droidamp
IssueTracker: https://github.com/microtower00/droidamp/issues
Changelog: https://github.com/microtower00/droidamp/releases

AutoName: DroidAmp

RepoType: git
Repo: https://github.com/microtower00/droidamp.git
Binaries: https://github.com/microtower00/droidamp/releases/download/v%v/droidamp-v%v-release.apk

Builds:
  - versionName: 0.2.0
    versionCode: 4
    commit: v0.2.0
    subdir: app
    gradle:
      - yes

AllowedAPKSigningKeys: b248de68bc47fa52d1c8ed0f00652860cb613e96aee4d02def104f6b7b3f2ebf

AutoUpdateMode: Version v%v
UpdateCheckMode: Tags
CurrentVersion: 0.2.0
CurrentVersionCode: 4
```

See [`FDROID_HANDOFF.md`](FDROID_HANDOFF.md) for the exact step-by-step release & submission checklist.
