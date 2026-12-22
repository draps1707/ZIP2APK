# Zip2Apk

**Phone-only Android CI/CD for Gemini & Antigravity — Zero Browser, Zero Terminal.**

Turn any Android `.zip` or Antigravity GitHub push into an installed, signed Release APK in ~60 seconds without ever opening the GitHub website.

---

## Core Features

- **1-Screen Minimal UI:** Repo picker, Branch picker (with 1-line latest commit status & new-branch push alerts), **Pick ZIP & Build**, **Fetch Latest APK**, and contextual **Merge to main**.
- **Antigravity Unbuilt-Commit Auto-Builder:** Tap **Fetch Latest APK** on any branch (even `perf-*` or feature branches). If Antigravity pushed code that wasn't built yet, Zip2Apk automatically triggers `workflow_dispatch`—and if the workflow is missing or disabled, **auto-repairs `.github/workflows/build.yml`** on that branch and builds the APK automatically.
- **1-Tap Merge to `main` + Auto-Clean + Conflict Helper:** Merge any test branch into `main` directly from the app, automatically delete the merged test branch, and if a merge conflict occurs, copy a ready-to-paste conflict fix prompt for Antigravity in one tap.
- **Recent Builds (Rollback):** Tap the History icon in the top bar to view and reinstall any of the last 5 working Release/Actions APKs in one tap.
- **Live Watcher (🔔):** Auto-watches your selected repo every 15s during active coding sessions and downloads new APKs automatically (auto-stops after 60m idle).
- **Parallel Multi-Repo Builds + Instant Cancel:** Build multiple apps at once with stacked live cards, separate APK files, separate notifications, and instant local+remote `✕` cancel.
- **1-Tap "Copy for AI" + "Retry Build":** Extracts exact Gradle/Kotlin errors into a ready-to-paste prompt for Antigravity/Gemini, plus a 1-tap **Retry** button on failed cards.
- **Auto "What's What" README & Auto-Inject `build.yml`:** Automatically documents raw projects and injects a cached Release workflow when missing.
