# Zip2Apk

**ZIP on your phone → Smart Diff Push → GitHub Actions Release Build → Auto-Download → Native Android Installer.**

A zero-bloat, ad-free Android utility for turning any Android project `.zip` into an installed, signed Release APK in ~60 seconds—without opening a browser, running Git commands, or taking screenshots of build errors.

---

## Core Features

- **1-Screen Minimal UI:** Repo picker, Branch picker (auto-remembered), and one big **Pick ZIP & Build** button.
- **Create New Repo In-App (`+`):** Starting a brand-new app? Tap `+` in the top bar, type a name, and Zip2Apk creates and selects the GitHub repo automatically—no browser needed.
- **Share / Open-With Support:** Tap **Share → Zip2Apk** or **Open with → Zip2Apk** on any `.zip` file to start building immediately.
- **No-Size-Limit Streaming & Smart Diffing:** Streams ZIPs directly to cache, strips wrapper folders, ignores junk (`build/`, `.gradle/`, `.git/`, `.idea/`), skips unchanged files via Git SHA-1, uploads normal files 6-way in parallel, and throttles >5 MB files sequentially to avoid OOM crashes.
- **Automated Commit Messages:** Auto-formats commits as `RepoName • vX.Y • 19 Dec 2026, 01:15 AM` by reading `versionName` from Gradle.
- **Background Foreground Service + Auto-Installer:** Monitors the GitHub Actions run in the background, downloads the signed Release APK, and opens Android's native **Install / Update** dialog automatically.
- **Built-in Error Extractor + 1-Tap "Copy for Gemini":** When a build fails, Zip2Apk fetches the failed job log, strips timestamps and Gradle noise, extracts the exact compiler/Gradle error, and lets you copy or share a ready-to-paste fix prompt in one tap.
- **Built-in Safeguards:**
  - **Wrong-Repo Safety Net:** Prompts for confirmation if the ZIP filename doesn't match the selected repository.
  - **`.github/` Protection:** Automatically preserves existing `.github/workflows/` files on GitHub if your uploaded ZIP doesn't include them.
  - **Auto-Init Empty Repos:** Silently initializes brand-new empty repositories without throwing a `409` error.
  - **Instant No-Workflow Check:** Notifies you immediately if a repo has no GitHub Actions workflow instead of polling.
  - **Auto-Cancel Older Builds:** Cancels older queued/running builds on the same branch so your latest push compiles right away.

---

## What's What (File Map)

| File | Purpose |
| :--- | :--- |
| `app/src/main/java/com/zip2apk/app/MainActivity.kt` | Minimal Jetpack Compose UI, repo/branch selectors, `+` new-repo creator, refresh button, Share/Open-With ZIP receiver, wrong-repo guard, and the 1-tap **Copy for Gemini** error card. |
| `app/src/main/java/com/zip2apk/app/GitHubClient.kt` | Repo creation, streaming ZIP extractor, Git SHA-1 diffing, memory-safe parallel blob uploader, Actions status poller, reliable `ZipFile` APK artifact downloader, and Gradle/Kotlin error log extractor. |
| `app/src/main/java/com/zip2apk/app/BuildService.kt` | Foreground service that runs the push → build → download pipeline in the background, updates notifications, and launches Android's package installer via `FileProvider`. |
| `app/src/main/java/com/zip2apk/app/Prefs.kt` | Encrypted local storage (`EncryptedSharedPreferences`) for your GitHub Personal Access Token (PAT) and last-used repository/branch. |
| `.github/workflows/build.yml` | Fast GitHub Actions workflow using Gradle caching, `-x lint -x test`, auto-incrementing `versionCode` (`github.run_number`), and fast Deflate artifacts. |
| `.github/workflows/generate-keystore.yml` | 1-click workflow to generate a permanent `.jks` signing keystore and its `KEYSTORE_BASE64.txt` directly inside GitHub. |

---

## Quick Setup

### 1. GitHub Personal Access Token (PAT)
Tap the ⚙️ icon in Zip2Apk and paste your PAT:
- **Classic PAT:** `repo` and `workflow` scopes.
- **Fine-grained PAT:** `Administration (Read & Write)` (for creating new repos), `Contents (Read & Write)`, and `Actions (Read & Write)`.

### 2. Permanent Release Signing (So Updates Never Ask to Uninstall)
1. Go to **Actions → Generate Permanent Keystore → Run workflow**.
2. Download the `permanent-keystore` artifact and open `KEYSTORE_BASE64.txt`.
3. Add these 4 secrets under **Settings → Secrets and variables → Actions**:
   - `KEYSTORE_BASE64` — contents of `KEYSTORE_BASE64.txt`
   - `KEYSTORE_PASSWORD` — password you entered
   - `KEY_ALIAS` — alias you entered
   - `KEY_PASSWORD` — password you entered

*(If these secrets are not set, `build.yml` automatically falls back to a temporary keystore so builds still succeed.)*

### 3. Android Permissions
- **Notifications:** Shows live build progress and alerts when the APK is ready (or if a build fails).
- **Install unknown apps:** Required once so Zip2Apk can trigger Android's native installer.
