#[cfg(desktop)]
mod capture;
mod claude;
mod extract;

use claude::{Input, DEFAULT_MODEL};
use tauri::{AppHandle, Emitter, Manager};

// Desktop keeps secrets in the OS keychain. Mobile uses the app-private data dir
// (shortcut: sandboxed but not hardware-backed; upgrade to Android Keystore / iOS Keychain).
#[cfg(desktop)]
fn get(_: &AppHandle, name: &str) -> Option<String> {
    keyring::Entry::new("skim", name).ok()?.get_password().ok()
}
#[cfg(desktop)]
fn set(_: &AppHandle, name: &str, v: &str) -> Result<(), String> {
    keyring::Entry::new("skim", name).and_then(|e| e.set_password(v)).map_err(|e| e.to_string())
}
#[cfg(mobile)]
fn get(app: &AppHandle, name: &str) -> Option<String> {
    std::fs::read_to_string(app.path().app_data_dir().ok()?.join(name)).ok()
}
#[cfg(mobile)]
fn set(app: &AppHandle, name: &str, v: &str) -> Result<(), String> {
    let d = app.path().app_data_dir().map_err(|e| e.to_string())?;
    std::fs::create_dir_all(&d).and_then(|_| std::fs::write(d.join(name), v)).map_err(|e| e.to_string())
}

#[tauri::command]
fn get_settings(app: AppHandle) -> serde_json::Value {
    serde_json::json!({"hasKey": get(&app, "api_key").is_some(), "model": get(&app, "model").unwrap_or(DEFAULT_MODEL.into())})
}

#[tauri::command]
fn save_settings(app: AppHandle, key: String, model: String) -> Result<(), String> {
    if !key.trim().is_empty() { set(&app, "api_key", key.trim())?; }
    set(&app, "model", if model.trim().is_empty() { DEFAULT_MODEL } else { model.trim() })
}

#[tauri::command]
async fn summarize_text(app: AppHandle, text: String) { summarize(&app, extract::from_text(&text).await).await }

/// Used by the Android share target: Kotlin writes the shared file into the app cache and hands over its path.
#[tauri::command]
async fn summarize_path(app: AppHandle, path: String) {
    let p = std::path::PathBuf::from(&path);
    // Only files in the app cache dir may be read, never arbitrary paths from the webview.
    let ok = app.path().cache_dir().ok().is_some_and(|c| p.canonicalize().is_ok_and(|p| p.starts_with(c.canonicalize().unwrap_or(c))));
    let input = if ok { extract::from_path(&p) } else { Err("File not allowed.".to_string()) };
    summarize(&app, input).await
}

fn show_near_cursor(app: &AppHandle) {
    let Some(w) = app.get_webview_window("main") else { return };
    #[cfg(desktop)]
    if let Ok(p) = app.cursor_position() { let _ = w.set_position(tauri::PhysicalPosition::new(p.x + 12.0, p.y + 12.0)); }
    let _ = w.show();
    let _ = w.set_focus();
}

async fn summarize(app: &AppHandle, input: Result<Input, String>) {
    show_near_cursor(app);
    let _ = app.emit("skim:reset", ());
    let res = async {
        let key = get(app, "api_key").ok_or("Add your Claude API key in settings (gear icon).")?;
        let model = get(app, "model").unwrap_or(DEFAULT_MODEL.into());
        claude::stream(&key, &model, &input?, |c| { let _ = app.emit("skim:chunk", c); }).await
    }.await;
    let _ = match res { Ok(()) => app.emit("skim:done", ()), Err(e) => app.emit("skim:error", e) };
}

#[cfg(desktop)]
fn setup_desktop(app: &mut tauri::App) -> Result<(), Box<dyn std::error::Error>> {
    use tauri_plugin_global_shortcut::GlobalShortcutExt;
    #[cfg(target_os = "macos")]
    app.set_activation_policy(tauri::ActivationPolicy::Accessory);
    let hotkey = if cfg!(target_os = "macos") { "Alt+S" } else { "Ctrl+Alt+S" };
    app.global_shortcut().register(hotkey)?;
    tauri::tray::TrayIconBuilder::new().icon(app.default_window_icon().unwrap().clone()).tooltip("Skim")
        .on_tray_icon_event(|t, ev| {
            if let tauri::tray::TrayIconEvent::Click { .. } = ev { show_near_cursor(t.app_handle()); }
        }).build(app)?;
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let b = tauri::Builder::default()
        .plugin(tauri_plugin_clipboard_manager::init())
        .plugin(tauri_plugin_deep_link::init());
    #[cfg(desktop)]
    let b = b
        .plugin(tauri_plugin_global_shortcut::Builder::new().with_handler(|app, _, ev| {
            if ev.state() == tauri_plugin_global_shortcut::ShortcutState::Pressed {
                let app = app.clone();
                tauri::async_runtime::spawn(async move { let i = capture::grab(&app).await; summarize(&app, i).await });
            }
        }).build())
        .on_window_event(|w, ev| {
            if let tauri::WindowEvent::DragDrop(tauri::DragDropEvent::Drop { paths, .. }) = ev {
                let (app, p) = (w.app_handle().clone(), paths.first().cloned());
                tauri::async_runtime::spawn(async move {
                    let i = p.ok_or("No file.".to_string()).and_then(|p| extract::from_path(&p));
                    summarize(&app, i).await
                });
            }
        })
        .setup(|app| setup_desktop(app));
    b.invoke_handler(tauri::generate_handler![get_settings, save_settings, summarize_text, summarize_path])
        .run(tauri::generate_context!())
        .expect("failed to run Skim");
}

#[cfg(all(test, desktop))]
mod tests {
    #[test] fn keychain_roundtrip() {
        let e = keyring::Entry::new("skim", "test_roundtrip").unwrap();
        e.set_password("v").unwrap();
        assert_eq!(e.get_password().unwrap(), "v");
        e.delete_credential().unwrap();
    }
}
