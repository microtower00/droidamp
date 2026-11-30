# DroidAmp v0.2.0 — F-Droid Submission & Maintainer Handoff

## 1. Release Keystore & Backup (CRITICAL — DO NOT LOSE OR COMMIT)

- **Keystore path (outside repo)**: `/home/michele/.config/droidamp-signing/droidamp-release.jks` (PKCS12, RSA 4096)
- **Signing properties path**: `/home/michele/.config/droidamp-signing/signing.properties` (`0600`)
- **Certificate DN**: `CN=DroidAmp, O=DroidAmp Project`
- **APK Signing Certificate SHA-256 Digest**:
  `b248de68bc47fa52d1c8ed0f00652860cb613e96aee4d02def104f6b7b3f2ebf`

**Action required**: Back up `/home/michele/.config/droidamp-signing/droidamp-release.jks` and `signing.properties` to an offline password manager / encrypted USB backup right away. Losing this key prevents upgrading existing users and invalidates F-Droid Reproducible Builds (`AllowedAPKSigningKeys`).

---

## 2. Configure GitHub Actions Secrets & Push Release (`v0.2.0`)

Local commits and annotated tag `v0.2.0` are prepared locally on branches `master` and `release`, and were intentionally **not pushed** yet because automated upload of the GitHub Actions signing secrets timed out waiting for interactive permission approval. Pushing `v0.2.0` before the secrets exist would cause `.github/workflows/release.yml` to fail or produce an unsigned APK.

1. **Upload the 4 repository secrets** on `microtower00/droidamp` (via GitHub UI `Settings -> Secrets and variables -> Actions`, or CLI):
   ```bash
   set -a
   source /home/michele/.config/droidamp-signing/signing.properties
   set +a
   base64 -w 0 /home/michele/.config/droidamp-signing/droidamp-release.jks | gh secret set RELEASE_KEYSTORE_BASE64 --repo microtower00/droidamp
   printf '%s' "$storePassword" | gh secret set RELEASE_KEYSTORE_PASSWORD --repo microtower00/droidamp
   printf '%s' "$keyAlias"      | gh secret set RELEASE_KEY_ALIAS --repo microtower00/droidamp
   printf '%s' "$keyPassword"   | gh secret set RELEASE_KEY_PASSWORD --repo microtower00/droidamp
   ```
   *(If `gh` is not installed/authenticated, upload those exact 4 names in GitHub Web UI -> Settings -> Secrets and variables -> Actions.)*

2. *(Optional before pushing `v0.2.0`)* **Remove legacy `1_rack_resting.png`** if you want only the 5 fresh `v0.2.0` screenshots in Fastlane before tagging `v0.2.0`:
   ```bash
   cd /home/michele/Documents/droidamp
   git rm fastlane/metadata/android/en-US/images/phoneScreenshots/1_rack_resting.png
   git commit -m "chore(fastlane): remove legacy alpha.1 resting screenshot"
   git checkout release && git merge --ff-only master && git checkout master
   git tag -f -a v0.2.0 -m "DroidAmp v0.2.0"
   ```

3. **Push `master`, `release`, and `v0.2.0` to GitHub**:
   ```bash
   cd /home/michele/Documents/droidamp
   git push origin master release v0.2.0
   ```
   Wait for `.github/workflows/release.yml` to finish and confirm it publishes:
   `https://github.com/microtower00/droidamp/releases/download/v0.2.0/droidamp-v0.2.0-release.apk`
- Reproducibility verified locally: signed R8 release APK (`app-release.apk`, `3,498,194` bytes) vs unsigned build (`DROIDAMP_KEYSTORE_PATH=/nonexistent ./gradlew assembleRelease`) had `216` ZIP payload entries with **`0` byte differences (`diffs: []`)**.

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
   *(If `fdroidserver` flags `gradle.properties` or anything in Fastlane, verify `fastlane/metadata/android/en-US/images/phoneScreenshots/` — see Section 4 below regarding `1_rack_resting.png`.)*
4. **Commit, push, and open the Merge Request**:
   ```bash
   git add metadata/com.droidamp.player.yml
   git commit -m "New Application: com.droidamp.player (v0.2.0)"
   git push -u origin add-com.droidamp.player
   ```
   Open the Merge Request URL printed by GitLab targeting `fdroid/fdroiddata:master`. Because `metadata/com.droidamp.player.yml` specifies `Binaries:` + `AllowedAPKSigningKeys:` + `AutoUpdateMode: Version v%v` + `UpdateCheckMode: Tags`, F-Droid's verification bot will independently build `v0.2.0`, verify bit-for-bit APK payload parity with the GitHub release APK, and serve your signed APK!

---

## 4. Quick Physical Device (`Pixel_11_Pro`) & Screenshot Notes

- **Physical Pixel 11 Pro (`67071FDKX0046A`)**: An ADB command targeting `Pixel_11_Pro` timed out waiting for interactive approval during the automated run, so the final signed `v0.2.0` APK should be manually installed and spot-checked on your Pixel:
  ```bash
  adb -s 67071FDKX0046A uninstall com.droidamp.player
  adb -s 67071FDKX0046A install /home/michele/Documents/droidamp/app/build/outputs/apk/release/app-release.apk
  ```
  Verify on hardware: cold launch -> `POST_NOTIFICATIONS` prompt on Play -> lockscreen media card seekbar & `Prev`/`Play`/`Pause`/`Next` -> `"Open With"` from Files app on `.mp3`, `.m3u8`, `.wsz`, `.eqf`.
- **Optional cleanup (`fastlane/metadata/android/en-US/images/phoneScreenshots/1_rack_resting.png`)**: Five fresh `v0.2.0` screenshots (`1_rack_playing.png`, `2_eq_presets_menu.png`, `3_library_browser.png`, `5_settings_audiophile.png`, `6_about_diagnostics.png`) were captured on `emulator-5554`, while the legacy `1_rack_resting.png` (depicting `alpha.1`) could not be removed automatically after an unrelated `rm` prompt timed out. Remove it with `git rm fastlane/metadata/android/en-US/images/phoneScreenshots/1_rack_resting.png` if you want only `v0.2.0` screenshots before F-Droid scrapes Fastlane metadata.
- **JVM Benchmarks (`./tools/run_benchmarks.sh`)**: Run `./tools/run_benchmarks.sh` once locally (timed out on permission prompt during automation).
