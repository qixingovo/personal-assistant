mod backend;
mod commands;
mod monitor;

use backend::{ensure_backend_started, BackendHandle, WORKBENCH_URL};
use commands::CapsuleState;
use monitor::TrayStatusItems;
use tauri::menu::{CheckMenuItemBuilder, Menu, MenuItemBuilder, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{
    AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Position, RunEvent, Size, WindowEvent,
};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};
use tauri_plugin_window_state::StateFlags;

fn show_main_window(app: &AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
    }
}

fn toggle_quickbar(app: &AppHandle) {
    let Some(win) = app.get_webview_window("quickbar") else {
        return;
    };
    if win.is_visible().unwrap_or(false) {
        let _ = win.hide();
        return;
    }
    let w = 640.0;
    let h = 152.0;
    let _ = win.set_size(Size::Logical(LogicalSize::new(w, h)));
    if let Ok(Some(mon)) = win.primary_monitor() {
        let scale = mon.scale_factor();
        let sw = (mon.size().width as f64) / scale;
        let sh = (mon.size().height as f64) / scale;
        let x = ((sw - w) * 0.5).max(0.0);
        let y = (sh * 0.18).max(40.0);
        let _ = win.set_position(Position::Logical(LogicalPosition::new(x, y)));
    }
    let _ = win.show();
    let _ = win.set_focus();
    let _ = win.emit("quickbar-focus", ());
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let start_minimized = std::env::args().any(|a| a == "--minimized");

    let app = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            show_main_window(app);
        }))
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            Some(vec!["--minimized"]),
        ))
        .plugin(tauri_plugin_notification::init())
        .plugin(
            tauri_plugin_window_state::Builder::default()
                .with_denylist(&["quickbar", "capsule"])
                .with_state_flags(StateFlags::POSITION | StateFlags::SIZE | StateFlags::MAXIMIZED)
                .build(),
        )
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, shortcut, event| {
                    if event.state() == ShortcutState::Pressed
                        && shortcut.matches(Modifiers::ALT, Code::Space)
                    {
                        toggle_quickbar(app);
                    }
                })
                .build(),
        )
        .manage(BackendHandle::new())
        .manage(CapsuleState::new())
        .invoke_handler(tauri::generate_handler![
            commands::quickbar_hide,
            commands::quickbar_set_height,
            commands::quickbar_create_task,
            commands::quickbar_web_search,
            commands::quickbar_connector_invoke,
            commands::quickbar_rag_search,
            commands::open_external_url,
            commands::capsule_get_state,
            commands::capsule_resolve_approval,
            commands::capsule_focus_task,
            commands::capsule_dismiss,
        ])
        .setup(move |app| {
            let shortcut = Shortcut::new(Some(Modifiers::ALT), Code::Space);
            let _ = app.global_shortcut().register(shortcut);

            let autostart_enabled = app.autolaunch().is_enabled().unwrap_or(false);
            let open_item = MenuItemBuilder::with_id("open", "打开个人助理").build(app)?;
            let quickbar_item =
                MenuItemBuilder::with_id("quickbar", "快速输入 (Alt+Space)").build(app)?;
            let status_relay = MenuItemBuilder::with_id("status_relay", "5G 云中继：检测中…")
                .enabled(false)
                .build(app)?;
            let status_lan = MenuItemBuilder::with_id("status_lan", "局域网 9901：检测中…")
                .enabled(false)
                .build(app)?;
            let autostart_item = CheckMenuItemBuilder::with_id("autostart", "开机静默自启")
                .checked(autostart_enabled)
                .build(app)?;
            let quit_item = MenuItemBuilder::with_id("quit", "完全退出").build(app)?;

            let sep1 = PredefinedMenuItem::separator(app)?;
            let sep2 = PredefinedMenuItem::separator(app)?;
            let menu = Menu::with_items(
                app,
                &[
                    &open_item,
                    &quickbar_item,
                    &status_relay,
                    &status_lan,
                    &sep1,
                    &autostart_item,
                    &sep2,
                    &quit_item,
                ],
            )?;

            app.manage(TrayStatusItems {
                relay: status_relay,
                lan: status_lan,
            });

            let autostart_menu_handle = autostart_item.clone();
            let mut tray_builder = TrayIconBuilder::with_id("main-tray")
                .menu(&menu)
                .tooltip("个人助理 · 桌面端（初始化中…）")
                .show_menu_on_left_click(false)
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main_window(tray.app_handle());
                    }
                })
                .on_menu_event(move |app, event| match event.id.as_ref() {
                    "open" => show_main_window(app),
                    "quickbar" => toggle_quickbar(app),
                    "autostart" => {
                        let currently = app.autolaunch().is_enabled().unwrap_or(false);
                        let res = if currently {
                            app.autolaunch().disable()
                        } else {
                            app.autolaunch().enable()
                        };
                        if res.is_ok() {
                            let _ = autostart_menu_handle.set_checked(!currently);
                        }
                    }
                    "quit" => {
                        if let Some(bh) = app.try_state::<BackendHandle>() {
                            bh.stop_owned();
                        }
                        app.exit(0);
                    }
                    _ => {}
                });

            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            tray_builder.build(app)?;

            if !start_minimized {
                show_main_window(app.handle());
            }

            let app_handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                let backend = app_handle.state::<BackendHandle>();
                match ensure_backend_started(backend.inner()).await {
                    Ok(_) => {
                        if let Some(win) = app_handle.get_webview_window("main") {
                            if let Ok(url) = WORKBENCH_URL.parse::<tauri::Url>() {
                                let _ = win.navigate(url);
                            }
                        }
                        monitor::spawn_monitor(app_handle.clone());
                    }
                    Err(err_msg) => {
                        if let Some(win) = app_handle.get_webview_window("main") {
                            let safe_json = serde_json::to_string(&err_msg)
                                .unwrap_or_else(|_| "\"启动后端失败\"".into());
                            let js = format!(
                                "var el=document.getElementById('status');if(el){{el.className='err';el.textContent={safe_json};}}"
                            );
                            let _ = win.eval(&js);
                            let _ = win.show();
                        }
                    }
                }
            });

            Ok(())
        })
        .on_window_event(|window, event| match window.label() {
            "main" => {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
            "quickbar" => match event {
                WindowEvent::CloseRequested { api, .. } => {
                    api.prevent_close();
                    let _ = window.hide();
                }
                WindowEvent::Focused(false) => {
                    let _ = window.hide();
                }
                _ => {}
            },
            "capsule" => {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
            _ => {}
        })
        .build(tauri::generate_context!())
        .expect("error while building Personal Assistant Desktop");

    app.run(|app_handle, event| {
        if let RunEvent::Exit = event {
            if let Some(bh) = app_handle.try_state::<BackendHandle>() {
                bh.stop_owned();
            }
        }
    });
}
