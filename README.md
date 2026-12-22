# Zip2Apk

**ZIP on your phone → Auto-Detect Repo → Smart Diff Push → GitHub Actions Release Build → 4x Parallel Download → Native Android Installer.**

A zero-bloat, ad-free Android utility for turning any Android project `.zip` into an installed, signed Release APK in ~60 seconds—without opening a browser, running Git commands, or taking screenshots of build errors.

---

## Core Features

- **1-Screen Minimal UI:** Repo picker, Branch picker (auto-remembered), **Pick ZIP & Build**, and **Fetch Latest APK**.
- **Antigravity / Auto-Fetch + Live Watcher:** Tap **Fetch Latest APK** anytime to pull the newest Release APK or attach to a running GitHub Actions build; tap the top-bar bell icon to auto-watch a repo every 15s and auto-download/install the moment a new APK lands.
- **Parallel Multi-Repo Builds + Instant Cancel:** Push a ZIP to one repo and immediately push another ZIP to a different repo without waiting—each build gets its own live card, cancel (`✕`) button (cancels both locally and on GitHub Actions), separate APK file, and separate notification.
- **True Auto-Detect Repo & Standalone Window (`singleTask`):** Open or Share any `.zip` from Gemini, Chrome, or Files—Zip2Apk opens in its own window, matches the ZIP name to your repo automatically, and starts pushing immediately.
- **Auto-Inject `build.yml` for Raw Android ZIPs:** Push a raw Android project ZIP to a brand-new repo with no workflow—Zip2Apk automatically injects a cached Release `build.yml` (with auto-signing for unsigned APKs and Rolling `latest` Release publishing).
- **Auto "What's What" README Generator:** If a pushed project has no `README.md` (or only a stub), Zip2Apk automatically generates a structured `README.md` with App Info, Permissions, Tech Stack, and a "What's What" file map.
- **Create New Repo In-App (`+`):** Tap `+` in the top bar, type a name, and Zip2Apk creates and selects the GitHub repo automatically.
- **Fast 4-Thread CDN Downloads:** Prefers direct Release APKs from GitHub's Fastly CDN (with Artifact fallback), splits downloads across 4 parallel HTTP `Range` streams, shows live MB/s progress, and auto-retries stalled chunks.
- **Built-in Error Extractor + 1-Tap "Copy for Gemini":** When a build fails, Zip2Apk fetches the failed job log, strips noise, extracts the exact compiler/Gradle error, and lets you copy or share a ready-to-paste fix prompt in one tap.
- **Built-in Safeguards:**
  - **Bundled Permanent Keystore (`app/release.jks`):** Seamless in-place Release updates without uninstalling.
  - **`.github/` & Keystore Protection:** Automatically preserves existing `.github/workflows/` and `.jks`/`.keystore` files on GitHub if an incoming ZIP omits them.
  - **Auto-Clean Cache:** Automatically deletes cached APKs and temp files older than 24 hours on launch.
  - **Auto-Init Empty Repos & Auto-Cancel Older Builds** on the same branch.

---

## What's What (File Map)

| File | Purpose |
| :--- | :--- |
| `app/src/main/java/com/zip2apk/app/MainActivity.kt` | Minimal Jetpack Compose UI, auto-detect repo matcher, stacked parallel build cards with active cancel, cache auto-cleanup, `+` new-repo creator, Share/Open-With receiver, and 1-tap **Copy for Gemini** error card. |
| `app/src/main/java/com/zip2apk/app/GitHubClient.kt` | Repo creation, streaming ZIP extractor, Auto-Inject `build.yml`, Auto "What's What" README generator, Git SHA-1 diffing, memory-safe parallel uploader, Actions poller/canceler, 4-thread CDN/Artifact downloader, and error log parser. |
| `app/src/main/java/com/zip2apk/app/BuildService.kt` | Multi-repo Foreground Service managing concurrent build jobs, instant local+remote cancellation, isolated per-repo APK files, and separate per-repo completion/error notifications. |
| `app/src/main/java/com/zip2apk/app/Prefs.kt` | Encrypted local storage (`EncryptedSharedPreferences`) for your GitHub PAT and last-used repository/branch. |
| `.github/workflows/build.yml` | Fast cached Gradle Release APK builder with auto-incrementing `versionCode`/`versionName` and Rolling `latest` Release publisher. |
| `.github/workflows/generate-keystore.yml` | 1-click workflow to generate a permanent `.jks` signing keystore and its `KEYSTORE_BASE64.txt` directly inside GitHub. |
