use serde::{Deserialize, Serialize};
use std::process::Command;
use std::sync::Mutex;
use std::time::Duration;
use tauri::{AppHandle, Emitter, LogicalSize, Manager, Size, State};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const API_BASE: &str = "http://127.0.0.1:9900";

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ApprovalCard {
    pub task_id: String,
    pub task_title: String,
    pub token_id: String,
    pub tool: String,
    pub args_summary: String,
    pub reason: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct OngoingCard {
    pub id: String,
    pub title: String,
    pub status: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct CapsuleSnapshot {
    pub approvals: Vec<ApprovalCard>,
    pub ongoing: Vec<OngoingCard>,
}

pub struct CapsuleState {
    pub snapshot: Mutex<CapsuleSnapshot>,
    pub dismissed_ongoing_key: Mutex<String>,
}

impl CapsuleState {
    pub fn new() -> Self {
        Self {
            snapshot: Mutex::new(CapsuleSnapshot::default()),
            dismissed_ongoing_key: Mutex::new(String::new()),
        }
    }
}

fn focus_main_task(app: &AppHandle, task_id: &str) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
        if !task_id.is_empty() {
            let safe_id = serde_json::to_string(task_id).unwrap_or_else(|_| "\"\"".into());
            let js = format!("window.__paSelectTask && window.__paSelectTask({safe_id});");
            let _ = win.eval(&js);
        }
    }
}

#[tauri::command]
pub fn quickbar_hide(app: AppHandle) {
    if let Some(win) = app.get_webview_window("quickbar") {
        let _ = win.hide();
    }
}

#[tauri::command]
pub fn quickbar_set_height(app: AppHandle, height: f64) {
    if let Some(win) = app.get_webview_window("quickbar") {
        let clamped = height.clamp(136.0, 480.0);
        let _ = win.set_size(Size::Logical(LogicalSize::new(640.0, clamped)));
    }
}

#[tauri::command]
pub async fn quickbar_create_task(
    app: AppHandle,
    title: String,
    prompt: String,
    role: String,
    pipeline: bool,
    autorun: bool,
) -> Result<String, String> {
    let clean_prompt = prompt.trim().to_string();
    if clean_prompt.is_empty() {
        return Err("请输入任务内容".into());
    }
    let clean_title = title.trim().to_string();
    let final_title = if clean_title.is_empty() {
        clean_prompt.chars().take(48).collect::<String>()
    } else {
        clean_title
    };

    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|e| format!("初始化请求失败：{e}"))?;

    let create_resp = client
        .post(format!("{API_BASE}/api/tasks"))
        .json(&serde_json::json!({
            "title": final_title,
            "prompt": clean_prompt,
            "kind": "coding",
            "domain": "projects",
            "role": role,
            "pipeline": pipeline,
        }))
        .send()
        .await
        .map_err(|e| format!("连接本地工作台失败：{e}"))?;

    let status = create_resp.status();
    let body: serde_json::Value = create_resp
        .json()
        .await
        .map_err(|e| format!("解析任务创建响应失败：{e}"))?;
    if !status.is_success() {
        let msg = body["error"].as_str().unwrap_or("创建任务失败");
        return Err(msg.to_string());
    }

    let task_id = body["id"]
        .as_str()
        .ok_or_else(|| "创建任务未返回任务 ID".to_string())?
        .to_string();

    if autorun {
        let _ = client
            .post(format!("{API_BASE}/api/tasks/{task_id}/run"))
            .json(&serde_json::json!({}))
            .send()
            .await;
    }

    if let Some(qb) = app.get_webview_window("quickbar") {
        let _ = qb.hide();
    }
    focus_main_task(&app, &task_id);
    Ok(task_id)
}

#[tauri::command]
pub async fn quickbar_web_search(query: String) -> Result<serde_json::Value, String> {
    let clean = query.trim().to_string();
    if clean.is_empty() {
        return Err("请输入搜索关键词".into());
    }
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(28))
        .build()
        .map_err(|e| format!("初始化请求失败：{e}"))?;

    let resp = client
        .post(format!("{API_BASE}/api/web/search"))
        .json(&serde_json::json!({ "query": clean, "limit": 5 }))
        .send()
        .await
        .map_err(|e| format!("请求本地搜索失败：{e}"))?;

    let status = resp.status();
    let body: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| format!("解析搜索结果失败：{e}"))?;
    if !status.is_success() {
        let msg = body["error"].as_str().unwrap_or("Firecrawl 搜索失败");
        return Err(msg.to_string());
    }
    Ok(body)
}

#[tauri::command]
pub async fn quickbar_connector_invoke(
    action: String,
    args: serde_json::Value,
) -> Result<serde_json::Value, String> {
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(20))
        .build()
        .map_err(|e| format!("初始化请求失败：{e}"))?;

    let resp = client
        .post(format!("{API_BASE}/api/connectors/invoke"))
        .json(&serde_json::json!({
            "action": action,
            "args": args,
            "source": "quickbar",
            "non_blocking": false
        }))
        .send()
        .await
        .map_err(|e| format!("请求桌面连接器失败：{e}"))?;

    let status = resp.status();
    let body: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| format!("解析连接器响应失败：{e}"))?;
    if !status.is_success() {
        let msg = body["error"].as_str().unwrap_or("连接器调用失败");
        return Err(msg.to_string());
    }
    Ok(body)
}

#[tauri::command]
pub async fn quickbar_rag_search(query: String) -> Result<serde_json::Value, String> {
    let clean = query.trim().to_string();
    if clean.is_empty() {
        return Err("请输入知识库检索关键词".into());
    }
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(18))
        .build()
        .map_err(|e| format!("初始化请求失败：{e}"))?;

    let resp = client
        .post(format!("{API_BASE}/api/rag/search"))
        .json(&serde_json::json!({ "query": clean, "top_k": 8 }))
        .send()
        .await
        .map_err(|e| format!("请求本地知识库失败：{e}"))?;

    let status = resp.status();
    let body: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| format!("解析知识库结果失败：{e}"))?;
    if !status.is_success() {
        let msg = body["error"].as_str().unwrap_or("知识库检索失败");
        return Err(msg.to_string());
    }
    Ok(body)
}

#[tauri::command]
pub fn open_external_url(url: String) -> Result<(), String> {
    let parsed = tauri::Url::parse(url.trim()).map_err(|_| "无效的网页链接".to_string())?;
    let scheme = parsed.scheme();
    if scheme != "http" && scheme != "https" {
        return Err("出于安全限制，仅允许打开 HTTP/HTTPS 网页链接".into());
    }
    #[cfg(windows)]
    {
        Command::new("explorer.exe")
            .arg(parsed.as_str())
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .map_err(|e| format!("打开浏览器失败：{e}"))?;
    }
    Ok(())
}

#[tauri::command]
pub fn capsule_get_state(state: State<'_, CapsuleState>) -> CapsuleSnapshot {
    state
        .snapshot
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default()
}

#[tauri::command]
pub async fn capsule_resolve_approval(
    app: AppHandle,
    task_id: String,
    token_id: String,
    decision: String,
) -> Result<(), String> {
    let client = reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|e| format!("初始化请求失败：{e}"))?;

    let resp = client
        .post(format!(
            "{API_BASE}/api/tasks/{task_id}/approvals/{token_id}"
        ))
        .json(&serde_json::json!({ "decision": decision }))
        .send()
        .await
        .map_err(|e| format!("提交审批失败：{e}"))?;

    if !resp.status().is_success() {
        let body: serde_json::Value = resp.json().await.unwrap_or_default();
        let msg = body["error"].as_str().unwrap_or("审批处理失败");
        return Err(msg.to_string());
    }

    let snap = {
        let st = app.state::<CapsuleState>();
        let mut guard = st.snapshot.lock().map_err(|_| "状态锁异常".to_string())?;
        guard.approvals.retain(|a| a.token_id != token_id);
        guard.clone()
    };

    if let Some(cap) = app.get_webview_window("capsule") {
        let _ = cap.emit("capsule-update", &snap);
        if snap.approvals.is_empty() && snap.ongoing.is_empty() {
            let _ = cap.hide();
        }
    }
    Ok(())
}

#[tauri::command]
pub fn capsule_focus_task(app: AppHandle, task_id: String) {
    focus_main_task(&app, &task_id);
}

#[tauri::command]
pub fn capsule_dismiss(app: AppHandle, state: State<'_, CapsuleState>) {
    let key = {
        let snap = state.snapshot.lock().ok();
        snap.map(|s| {
            s.ongoing
                .iter()
                .map(|t| t.id.as_str())
                .collect::<Vec<_>>()
                .join(",")
        })
        .unwrap_or_default()
    };
    if let Ok(mut d) = state.dismissed_ongoing_key.lock() {
        *d = key;
    }
    if let Some(cap) = app.get_webview_window("capsule") {
        let _ = cap.hide();
    }
}
