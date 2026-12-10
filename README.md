# mini-tldr (Skim)

A tiny widget that gives you a minimalist TL;DR of whatever you are looking at: select text, press a hotkey (Mac ⌥S, Windows Ctrl+Alt+S) or Share to it on Android/iOS. Text, links, PDFs, images and docx go to Claude with your own API key (stored in the OS keychain).

Tauri 2 (Rust + one plain HTML card). Desktop: `npm install && npx tauri dev`. Android: `npx tauri android build --apk` (see `.github/workflows/build.yml` for the NDK setup). iOS share extension is untested.
