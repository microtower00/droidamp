# DroidAmp v0.2.0 — F-Droid Submission & Maintainer Handoff

## 1. Release Keystore & Backup (CRITICAL — DO NOT LOSE OR COMMIT)

- **Keystore path (outside repo)**: `/home/michele/.config/droidamp-signing/droidamp-release.jks` (PKCS12, RSA 4096)
- **Signing properties path**: `/home/michele/.config/droidamp-signing/signing.properties` (`0600`)
- **Certificate DN**: `CN=DroidAmp, O=DroidAmp Project`
- **APK Signing Certificate SHA-256 Digest**:
  `b248de68bc47fa52d1c8ed0f00652860cb613e96aee4d02def104f6b7b3f2ebf`

**Action required**: Back up `/home/michele/.config/droidamp-signing/droidamp-release.jks` and `signing.properties` to an offline password manager / encrypted USB backup right away. Losing this key prevents upgrading existing users and invalidates F-Droid Reproducible Builds (`AllowedAPKSigningKeys`).

---

## 2. Commit Final Fixes, Configure GitHub Secrets & Push Release (`v0.2.0`)

The final review fixes and removal of legacy `1_rack_resting.png` are verified in the local working tree on `master` (above `231f9d6`). Committing, re-tagging `v0.2.0`, and pushing were left for you because `gh` CLI is not installed/authenticated on this workstation (and pushing `v0.2.0` before the signing secrets exist would cause `.github/workflows/release.yml` to fail or fail to sign the release APK).

1. **Commit the verified working-tree fixes, fast-forward `release`, and move tag `v0.2.0`**:
   ```bash
   cd /home/michele/Documents/droidamp
   git rm -r --cached tools/wsz-augment/__pycache__
   git add -A
   git commit -m "fix(release): harden headless resumption, session mutex, VCS reproducibility, and TalkBack semantics"
   git checkout release && git merge --ff-only master && git checkout master
   git tag -f -a v0.2.0 -m "DroidAmp v0.2.0"
   ```

2. **Upload the 4 repository secrets** on `microtower00/droidamp` via GitHub Web UI (`Settings -> Secrets and variables -> Actions`), or after installing & authenticating `gh`:
   ```bash
   set -a
   source /home/michele/.config/droidamp-signing/signing.properties
   set +a
   base64 -w 0 /home/michele/.config/droidamp-signing/droidamp-release.jks | gh secret set RELEASE_KEYSTORE_BASE64 --repo microtower00/droidamp
   printf '%s' "$storePassword" | gh secret set RELEASE_KEYSTORE_PASSWORD --repo microtower00/droidamp
   printf '%s' "$keyAlias"      | gh secret set RELEASE_KEY_ALIAS --repo microtower00/droidamp
   printf '%s' "$keyPassword"   | gh secret set RELEASE_KEY_PASSWORD --repo microtower00/droidamp
   ```

3. **Push `master`, `release`, and `v0.2.0` to GitHub**:
   ```bash
   cd /home/michele/Documents/droidamp
   git push origin master release v0.2.0
   ```
   Wait for `.github/workflows/release.yml` to finish and confirm it publishes:
   `https://github.com/microtower00/droidamp/releases/download/v0.2.0/droidamp-v0.2.0-release.apk`
- Reproducibility verified locally on the final code: signed R8 release APK (`app-release.apk`, `3,498,609` bytes) vs unsigned build (`app-release-unsigned.apk`, `3,494,513` bytes via `DROIDAMP_KEYSTORE_PATH=/nonexistent ./gradlew assembleRelease`) matched bit-for-bit across all `215` ZIP payload entries (`0` byte differences, with `META-INF/version-control-info.textproto` excluded via `vcsInfo { include = false }`).

---

## 3. Submit to F-Droid (`gitlab.com/fdroid/fdroiddata`) in < 2 Minutes

GitLab credentials (`glab` / token) are not present on this machine, so the Merge Request to `fdroiddata` requires your GitLab login:

1. **Fork & clone `fdroiddata`** (via GitLab UI or SSH):
   - Fork https://gitlab.com/fdroid/fdroiddata to your GitLab account.
   - Clone your fork:
     ```bash
     git clone git@gitlab.com:<your-gitlab-user>/fdroiddata.git
     cd fdroiddata
     git checkout -b add-com.droidamp.player
     ```
2. **Copy the pre-verified metadata recipe** from this repo:
   ```bash
   cp /home/michele/Documents/droidamp/metadata/com.droidamp.player.yml metadata/com.droidamp.player.yml
   ```
3. **Optional local check** (if `fdroidserver` / Docker is installed):
   ```bash
   fdroid readmeta
   fdroid lint com.droidamp.player
   ```
4. **Commit, push, and open the Merge Request**:
   ```bash
   git add metadata/com.droidamp.player.yml
   git commit -m "New Application: com.droidamp.player (v0.2.0)"
   git push -u origin add-com.droidamp.player
   ```
   Open the Merge Request URL printed by GitLab targeting `fdroid/fdroiddata:master`. Because `metadata/com.droidamp.player.yml` specifies `Binaries:` + `AllowedAPKSigningKeys:` + `AutoUpdateMode: Version v%v` + `UpdateCheckMode: Tags`, F-Droid's verification bot will independently build `v0.2.0`, verify bit-for-bit APK payload parity with the GitHub release APK, and serve your signed APK!

---

## 4. Physical Device (`Pixel_11_Pro`) & Instrumentation Test Verification

- **Physical Pixel 11 Pro (`67071FDKX0046A`, Android 17)**: Currently still has `v0.1.0-alpha.3` (`versionCode = 3`, debug-signed) installed because interactive ADB `uninstall`/`install` was not re-attempted without user confirmation. Install and verify the final signed `v0.2.0` release APK on your Pixel:
  ```bash
  adb -s 67071FDKX0046A uninstall com.droidamp.player
  adb -s 67071FDKX0046A install /home/michele/Documents/droidamp/app/build/outputs/apk/release/app-release.apk
  ```
  Verify on hardware: cold launch -> `POST_NOTIFICATIONS` prompt on Play (media card appears immediately upon grant) -> lockscreen media card seekbar & `Prev`/`Play`/`Pause`/`Next` -> background kill + lockscreen Play (`onPlaybackResumption` with EQ/PEQ/DSP/repeat/volume active) -> `"Open With"` from Files app on `.mp3`, `.m3u8`, `.wsz`, `.eqf`.
- **Android Instrumentation Suite (`connectedDebugAndroidTest`)**: Compiles cleanly (`compileDebugAndroidTestKotlin` verified), while live execution on emulator/device was skipped due to tight host RAM (~1.58 GB free, 2 GB swap full). Run `./gradlew connectedDebugAndroidTest --no-daemon --max-workers=1` against `Pixel_11_Pro` (or after freeing host RAM for `medium_phone`).
- **Fastlane Screenshots**: Obsolete `alpha.1` `1_rack_resting.png` has been removed; `fastlane/metadata/android/en-US/images/phoneScreenshots/` contains only the 5 fresh `v0.2.0` screenshots (`1_rack_playing.png`, `2_eq_presets_menu.png`, `3_library_browser.png`, `5_settings_audiophile.png`, `6_about_diagnostics.png`).
- **JVM Benchmarks**: `./tools/run_benchmarks.sh` passed (`0` failures across all 30 metrics).
