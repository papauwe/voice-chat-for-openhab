# Submitting "Voice Chat for openHAB" to F-Droid

This document records the F-Droid submission for the app with the application ID
**`de.schusterimweb.voicechat`** and the metadata template in
[`docs/fdroiddata/de.schusterimweb.voicechat.yml`](fdroiddata/de.schusterimweb.voicechat.yml).

## What is already prepared in the repo

- **Floss license**: `LICENSE` (EPL-2.0) + `NOTICE` (with third-party licenses).
- **Fastlane metadata** (`fastlane/metadata/android/en-US/`):
  title, short_description, full_description, changelogs (`1.txt`–`4.txt`),
  screenshots and `images/icon.png` (512x512).
- **No non-free dependencies** (no Firebase/GMS/Crashlytics/ads/trackers);
  every library is FLOSS and comes from Maven Central / Google Maven.
- **Gradle wrapper committed** (`gradlew`, `gradle-wrapper.jar`, properties);
  `distributionUrl` points to the official HTTPS Gradle 8.11.1 distribution.
- **Release build works without a keystore**: `app/build.gradle.kts` only signs
  the release variant if `keystore.properties` exists. F-Droid builds the
  release variant unsigned and signs it with its own key.
- **Release tags**: `v0.1.0`, `v0.1.1`, `v0.1.2`, ... (a version tag is required
  for the `Builds:` entry).

## Release step (required before submitting)

The application ID changed from `de.openhabvoice` to `de.schusterimweb.voicechat`.
F-Droid builds from a **tagged commit**, so the new ID must first be released:

1. Commit all changes (the ID rename, version bump to `0.1.3` / `versionCode 4`,
   `changelogs/4.txt`).
2. Create and push the tag: `git tag v0.1.3 && git push origin v0.1.3`.
3. Make sure `Builds.commit` in the metadata YAML matches this tag (`v0.1.3`).

## Submit to F-Droid

Two equivalent routes:

### A. Request For Packaging (RFP) issue (simplest)

Open an issue on the F-Droid submissions tracker and describe the app + link to
the source repo. A maintainer creates the metadata and runs the checks.

- Queue: https://gitlab.com/fdroid/fdroiddata/-/issues (label `Request For Packaging`)

### B. Merge Request against fdroiddata (fastest)

1. Fork https://gitlab.com/fdroid/fdroiddata
2. Copy `docs/fdroiddata/de.schusterimweb.voicechat.yml` to
   `metadata/de.schusterimweb.voicechat.yml` in the fork.
3. Open a merge request.

## What the F-Droid CI checks (and why we pass)

- **Metadata lint / Fastlane**: fields + fastlane structure (title,
  short_description < 80 chars without trailing dot, full_description,
  changelogs named by versionCode, screenshots). *Pass.*
- **Dependencies**: only FLOSS libraries from trusted Maven repos, no
  proprietary tracking/ads. *Pass.*
- **Gradle wrapper**: wrapper jar + properties committed, official distribution
  URL, no version mismatch. *Pass.*
- **License**: `EPL-2.0` (OSI/FSF recognised FLOSS). *Pass.*
- **Build**: `gradle: yes` -> `./gradlew assembleRelease` (unsigned), then
  F-Droid signs the APK. No `prebuild`/keystore needed. *Expected to pass.*
- **GitHub Actions**: not used by F-Droid. F-Droid builds from source on its own
  infrastructure; the existing `.github/workflows` are irrelevant to inclusion
  and do not need to change.

## Anti-Feature note (no `NonFreeNet`)

The app is a client for the self-hosted FLOSS server **openHAB** and is
**LLM-agnostic**. It contains no proprietary endpoint and no hard-coded cloud
LLM:

- Requests go to the user-configured openHAB server URL (`/rest/voice/interpreters`,
  `/rest/habot/chat`, `/rest/voice/interpret`, or a custom endpoint).
- Which interpreter answers (HABot rule-based, a local/self-hosted LLM, or a
  ChatGPT binding) is configured **entirely on the server**. HABot works without
  any LLM.
- Offline speech recognition (the fallback for devices without a speech service)
  uses Apache-2.0 Vosk models downloaded at runtime from alphacephei.com.

Therefore no `NonFreeNet` / `NonFreeDep` anti-feature applies.

## Application ID note

The application ID `de.schusterimweb.voicechat` is rooted in the developer's own
domain `schuster-im-web.de` (hyphens are not allowed in Android package names,
so the domain maps to `de.schusterimweb`). The previous ID `de.openhabvoice`
was based on a non-existent domain and contained the protected name "openHAB".

## Timeline

After the metadata is merged into `fdroiddata`, it typically takes ~24–48 hours
until the app appears in the main F-Droid repository (APK signing requires a
manual maintainer step).
