# Skim (mini-tldr)

Select anything, press a hotkey (or tap the floating bubble on Android) and get a minimalist TL;DR: one sentence, a few key points, and a Read / Skim / Skip verdict. Works on text, links, PDFs, images and docx.

## Download

| Platform | File |
|---|---|
| **Mac** (Apple silicon) | [Skim-macos-apple-silicon.dmg](../../releases/latest/download/Skim-macos-apple-silicon.dmg) |
| **Windows** | [Skim-windows-setup.exe](../../releases/latest/download/Skim-windows-setup.exe) ([.msi](../../releases/latest/download/Skim-windows.msi)) |
| **Android** | [Skim-android.apk](../../releases/latest/download/Skim-android.apk) |
| iPhone / iPad | not available yet (share extension is untested) |

All releases: [Releases page](../../releases). The repo is private, so you must be signed in to GitHub with access.

### Install notes
- **Mac:** open the `.dmg`, drag Skim to Applications, then right-click > Open the first time (the app is not notarized). Allow Accessibility so the hotkey can copy your selection. Hotkey: **⌥S**.
- **Windows:** run the installer. If SmartScreen warns, choose More info > Run anyway. Hotkey: **Ctrl+Alt+S**.
- **Android:** open the APK and allow installs from your browser or Files app. Open Skim, turn on its Accessibility service, and download an on-device model (or share text/links/PDFs to Skim). Tap the floating **S** on any page.
- Desktop needs your Claude API key (gear icon); it is stored in the OS keychain. On Android the default summarizer runs on the phone.

These are unsigned test builds.

## Build from source
Tauri 2 (Rust + one HTML card). Desktop: `npm install && npx tauri dev`. Android: see `.github/workflows/build.yml` for the NDK setup. CI builds all platforms on every push to `main`; pushing a tag like `v0.1.1` publishes a release.
