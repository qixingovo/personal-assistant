use crate::commands::{ApprovalCard, CapsuleSnapshot, CapsuleState, OngoingCard};
use serde::Deserialize;
use std::collections::HashSet;
use std::time::Duration;
use tauri::menu::MenuItem;
use tauri::{AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Position, Size, Wry};
use tauri_plugin_notification::NotificationExt;

const SUMMARY_URL: &str = "http://127.0.0.1:9900/api/desktop/summary";

#[derive(Clone)]
pub struct TrayStatusItems {
    pub relay: MenuItem<Wry>,
    pub lan: MenuItem<Wry>,
}

#[allow(dead_code)]
#[derive(Debug, Deserialize, Default)]
struct RelaySummary {
    #[serde(default)]
    status: String,
    #[serde(default)]
    username: String,
    #[serde(default)]
    active_tasks: usize,
}

#[derive(Debug, Deserialize, Default)]
struct LanSummary {
    #[serde(default)]
    running: bool,
    #[serde(default)]
    enabled: bool,
    #[serde(default)]
    port: u16,
}

#[derive(Debug, Deserialize, Default)]
struct TaskItem {
    #[serde(default)]
    id: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    status: String,
    #[serde(default)]
    updated_at: String,
}

#[derive(Debug, Deserialize, Default)]
struct ApprovalItem {
    #[serde(default)]
    task_id: String,
    #[serde(default)]
    task_title: String,
    #[serde(default)]
    token_id: String,
    #[serde(default)]
    tool: String,
    #[serde(default)]
    args_summary: String,
    #[serde(default)]
    reason: String,
}

#[derive(Debug, Deserialize, Default)]
struct DesktopSummary {
    #[serde(default)]
    relay: RelaySummary,
    #[serde(default)]
    lan: LanSummary,
    #[serde(default)]
    ongoing_tasks: Vec<TaskItem>,
    #[serde(default)]
    recent_finished: Vec<TaskItem>,
    #[serde(default)]
    pending_approvals: Vec<ApprovalItem>,
}

fn relay_label(r: &RelaySummary) -> String {
    match r.status.as_str() {
        "online" => {
            if r.username.is_empty() {
                "5G 云中继：在线".into()
            } else {
                format!("5G 云中继：在线（{}）", r.username)
            }
        }
        "connecting" => "5G 云中继：连接中…".into(),
        "paused" => "5G 云中继：已暂停".into(),
        "unauthenticated" => "5G 云中继：未登录账号".into(),
        "error" => "5G 云中继：连接异常".into(),
        _ => "5G 云中继：未启用".into(),
    }
}

fn lan_label(l: &LanSummary) -> String {
    let port = if l.port == 0 { 9901 } else { l.port };
    if l.running {
        format!("局域网 {port}：运行中")
    } else if !l.enabled {
        format!("局域网 {port}：已关闭")
    } else {
        format!("局域网 {port}：未启动")
    }
}

fn send_toast(app: &AppHandle, title: &str, body: &str) {
    let _ = app.notification().builder().title(title).body(body).show();
}

fn sync_capsule_window(app: &AppHandle, summary: &DesktopSummary) {
    let snap = CapsuleSnapshot {
        approvals: summary
            .pending_approvals
            .iter()
            .map(|a| ApprovalCard {
                task_id: a.task_id.clone(),
                task_title: a.task_title.clone(),
                token_id: a.token_id.clone(),
                tool: a.tool.clone(),
                args_summary: a.args_summary.clone(),
                reason: a.reason.clone(),
            })
            .collect(),
        ongoing: summary
            .ongoing_tasks
            .iter()
            .map(|t| OngoingCard {
                id: t.id.clone(),
                title: t.title.clone(),
                status: t.status.clone(),
            })
            .collect(),
    };

    let ongoing_key = snap
        .ongoing
        .iter()
        .map(|t| t.id.as_str())
        .collect::<Vec<_>>()
        .join(",");

    let st = app.state::<CapsuleState>();
    if let Ok(mut guard) = st.snapshot.lock() {
        *guard = snap.clone();
    }
    let dismissed_key = {
        let mut d = st.dismissed_ongoing_key.lock().unwrap();
        if ongoing_key.is_empty() {
            d.clear();
        }
        d.clone()
    };

    let Some(cap) = app.get_webview_window("capsule") else {
        return;
    };

    let has_approvals = !snap.approvals.is_empty();
    let main_focused = app
        .get_webview_window("main")
        .map(|w| w.is_visible().unwrap_or(false) && w.is_focused().unwrap_or(false))
        .unwrap_or(false);

    let should_show =
        has_approvals || (!snap.ongoing.is_empty() && !main_focused && ongoing_key != dismissed_key);

    if should_show {
        let h = if has_approvals { 188.0 } else { 88.0 };
        let w = 360.0;
        let _ = cap.set_size(Size::Logical(LogicalSize::new(w, h)));
        if let Ok(Some(mon)) = cap.primary_monitor() {
            let scale = mon.scale_factor();
            let sw = (mon.size().width as f64) / scale;
            let sh = (mon.size().height as f64) / scale;
            let x = (sw - w - 20.0).max(0.0);
            let y = (sh - h - 64.0).max(0.0);
            let _ = cap.set_position(Position::Logical(LogicalPosition::new(x, y)));
        }
        let _ = cap.emit("capsule-update", &snap);
        if !cap.is_visible().unwrap_or(false) {
            let _ = cap.show();
        }
    } else if cap.is_visible().unwrap_or(false) {
        let _ = cap.hide();
    }
}

pub fn spawn_monitor(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        let client = match reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_millis(2000))
            .build()
        {
            Ok(c) => c,
            Err(_) => return,
        };

        let mut initialized = false;
        let mut known_finished: HashSet<String> = HashSet::new();
        let mut known_approvals: HashSet<String> = HashSet::new();

        loop {
            if let Ok(resp) = client.get(SUMMARY_URL).send().await {
                if let Ok(summary) = resp.json::<DesktopSummary>().await {
                    let r_text = relay_label(&summary.relay);
                    let l_text = lan_label(&summary.lan);
                    if let Some(items) = app.try_state::<TrayStatusItems>() {
                        let _ = items.relay.set_text(&r_text);
                        let _ = items.lan.set_text(&l_text);
                    }
                    if let Some(tray) = app.tray_by_id("main-tray") {
                        let mut tip = format!("个人助理 · {r_text} · {l_text}");
                        if !summary.ongoing_tasks.is_empty() {
                            tip.push_str(&format!(" · 运行中 {}", summary.ongoing_tasks.len()));
                        }
                        if !summary.pending_approvals.is_empty() {
                            tip.push_str(&format!(" · 待审批 {}", summary.pending_approvals.len()));
                        }
                        let _ = tray.set_tooltip(Some(&tip));
                    }

                    sync_capsule_window(&app, &summary);

                    if !initialized {
                        for t in &summary.recent_finished {
                            known_finished.insert(format!("{}:{}:{}", t.id, t.status, t.updated_at));
                        }
                        for a in &summary.pending_approvals {
                            known_approvals.insert(a.token_id.clone());
                        }
                        initialized = true;
                    } else {
                        for a in &summary.pending_approvals {
                            if known_approvals.insert(a.token_id.clone()) {
                                let body = format!(
                                    "任务「{}」请求执行工具 {}：{}",
                                    a.task_title,
                                    a.tool,
                                    a.args_summary.chars().take(80).collect::<String>()
                                );
                                send_toast(&app, "个人助理 · 需要工具审批", &body);
                            }
                        }
                        for t in &summary.recent_finished {
                            let key = format!("{}:{}:{}", t.id, t.status, t.updated_at);
                            if known_finished.insert(key) {
                                let title = if t.status == "completed" {
                                    "任务已完成"
                                } else {
                                    "任务执行失败"
                                };
                                send_toast(&app, &format!("个人助理 · {title}"), &t.title);
                            }
                        }
                    }
                }
            }
            tokio::time::sleep(Duration::from_millis(2500)).await;
        }
    });
}
