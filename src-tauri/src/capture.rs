use crate::claude::Input;
use enigo::{Direction, Enigo, Key, Keyboard, Settings};
use std::{io::Cursor, time::Duration};
use tauri::AppHandle;
use tauri_plugin_clipboard_manager::ClipboardExt;

/// Current selection via a synthetic copy (clipboard is restored), else a screenshot of the primary screen.
pub async fn grab(app: &AppHandle) -> Result<Input, String> {
    let old = app.clipboard().read_text().ok();
    let _ = app.clipboard().clear();
    tokio::time::sleep(Duration::from_millis(250)).await; // let the hotkey's modifiers release
    copy_keystroke()?;
    tokio::time::sleep(Duration::from_millis(250)).await;
    let sel = app.clipboard().read_text().unwrap_or_default();
    if let Some(o) = old { let _ = app.clipboard().write_text(o); }
    if !sel.trim().is_empty() { return Ok(Input::Text(sel)); }
    screenshot().map(Input::Image)
}

fn copy_keystroke() -> Result<(), String> {
    let m = if cfg!(target_os = "macos") { Key::Meta } else { Key::Control };
    let mut e = Enigo::new(&Settings::default()).map_err(|e| format!("Keyboard access denied: {e}"))?;
    let err = |e: enigo::InputError| e.to_string();
    e.key(m, Direction::Press).map_err(err)?;
    e.key(Key::Unicode('c'), Direction::Click).map_err(err)?;
    e.key(m, Direction::Release).map_err(err)
}

fn screenshot() -> Result<Vec<u8>, String> {
    let img = xcap::Monitor::all().map_err(|e| e.to_string())?.into_iter().next()
        .ok_or("No screen found.")?.capture_image().map_err(|e| format!("Screen capture failed: {e}"))?;
    let mut out = Cursor::new(Vec::new());
    img.write_to(&mut out, image::ImageFormat::Png).map_err(|e| e.to_string())?;
    Ok(out.into_inner())
}
