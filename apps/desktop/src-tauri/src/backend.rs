use std::fs::OpenOptions;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::Duration;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub const WORKBENCH_URL: &str = "http://127.0.0.1:9900/";
pub const HEALTH_URL: &str = "http://127.0.0.1:9900/api/health";

pub struct BackendHandle {
    child: Mutex<Option<Child>>,
    owned: AtomicBool,
}

impl BackendHandle {
    pub fn new() -> Self {
        Self {
            child: Mutex::new(None),
            owned: AtomicBool::new(false),
        }
    }

    pub fn stop_owned(&self) {
        if !self.owned.load(Ordering::SeqCst) {
            return;
        }
        if let Ok(mut guard) = self.child.lock() {
            if let Some(mut child) = guard.take() {
                let _ = child.kill();
                let _ = child.wait();
            }
        }
    }
}

pub async fn is_backend_healthy() -> bool {
    let client = match reqwest::Client::builder()
        .no_proxy()
        .timeout(Duration::from_millis(1200))
        .build()
    {
        Ok(c) => c,
        Err(_) => return false,
    };
    match client.get(HEALTH_URL).send().await {
        Ok(resp) => resp.status().is_success(),
        Err(_) => false,
    }
}

fn is_valid_workspace(dir: &Path) -> bool {
    dir.join("apps").join("cowork").join("server.py").is_file()
}

pub fn resolve_workspace() -> Result<PathBuf, String> {
    if let Ok(env_ws) = std::env::var("PA_WORKSPACE") {
        let p = PathBuf::from(env_ws.trim());
        if is_valid_workspace(&p) {
            return Ok(p);
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            let marker = exe_dir.join("cowork-workspace.txt");
            if let Ok(raw) = std::fs::read_to_string(marker) {
                let p = PathBuf::from(raw.trim());
                if is_valid_workspace(&p) {
                    return Ok(p);
                }
            }
            for anc in exe_dir.ancestors() {
                if is_valid_workspace(anc) {
                    return Ok(anc.to_path_buf());
                }
            }
        }
    }
    if let Some(compiled) = option_env!("PA_DEFAULT_WORKSPACE") {
        let p = PathBuf::from(compiled);
        if is_valid_workspace(&p) {
            return Ok(p);
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        for anc in cwd.ancestors() {
            if is_valid_workspace(anc) {
                return Ok(anc.to_path_buf());
            }
        }
    }
    Err("未能定位 Personal Assistant 仓库目录（apps/cowork/server.py）。可设置环境变量 PA_WORKSPACE。".into())
}

fn probe_python(program: &str, prefix_args: &[&str]) -> bool {
    let mut cmd = Command::new(program);
    cmd.args(prefix_args)
        .args(["-c", "import fastapi, uvicorn, requests"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);
    cmd.status().map(|s| s.success()).unwrap_or(false)
}

fn find_working_python(workspace: &Path) -> Result<(String, Vec<String>), String> {
    let mut candidates: Vec<(String, Vec<String>)> = Vec::new();
    if let Ok(custom) = std::env::var("PA_PYTHON") {
        let c = custom.trim().to_string();
        if !c.is_empty() {
            candidates.push((c, Vec::new()));
        }
    }
    candidates.push(("python".into(), Vec::new()));
    candidates.push(("py".into(), vec!["-3".into()]));
    let venv_py = workspace
        .join("trials")
        .join("cowagent-venv")
        .join("Scripts")
        .join("python.exe");
    if venv_py.is_file() {
        candidates.push((venv_py.to_string_lossy().to_string(), Vec::new()));
    }

    for (prog, prefix) in candidates {
        let refs: Vec<&str> = prefix.iter().map(|s| s.as_str()).collect();
        if probe_python(&prog, &refs) {
            return Ok((prog, prefix));
        }
    }
    Err("未找到可用的 Python 运行环境（需已安装 fastapi、uvicorn、requests）。".into())
}

fn find_sidecar_bin() -> Option<PathBuf> {
    if let Ok(env_bin) = std::env::var("PA_BACKEND_BIN") {
        let p = PathBuf::from(env_bin.trim());
        if p.is_file() {
            return Some(p);
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            let sidecar = dir.join("pa-cowork-server.exe");
            if sidecar.is_file() {
                return Some(sidecar);
            }
        }
    }
    None
}

pub async fn ensure_backend_started(handle: &BackendHandle) -> Result<bool, String> {
    if is_backend_healthy().await {
        return Ok(false);
    }

    let workspace = resolve_workspace()?;
    let data_dir = workspace.join("cowork-data");
    let _ = std::fs::create_dir_all(&data_dir);
    let log_path = data_dir.join("desktop-backend.log");

    let mut cmd = if let Some(sidecar) = find_sidecar_bin() {
        Command::new(sidecar)
    } else {
        let (py, prefix) = find_working_python(&workspace)?;
        let server_py = workspace.join("apps").join("cowork").join("server.py");
        let mut c = Command::new(py);
        c.args(prefix);
        c.arg(server_py);
        c
    };

    cmd.current_dir(&workspace)
        .env("PYTHONUTF8", "1")
        .env("COWORK_EMBEDDED_SERVICES", "1")
        .stdin(Stdio::null());

    if let Ok(log_out) = OpenOptions::new().create(true).append(true).open(&log_path) {
        if let Ok(log_err) = log_out.try_clone() {
            cmd.stdout(Stdio::from(log_out));
            cmd.stderr(Stdio::from(log_err));
        }
    } else {
        cmd.stdout(Stdio::null()).stderr(Stdio::null());
    }

    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let child = cmd
        .spawn()
        .map_err(|e| format!("拉起统一后端失败：{e}"))?;

    if let Ok(mut guard) = handle.child.lock() {
        *guard = Some(child);
    }
    handle.owned.store(true, Ordering::SeqCst);

    for _ in 0..84 {
        tokio::time::sleep(Duration::from_millis(300)).await;
        if is_backend_healthy().await {
            return Ok(true);
        }
        let exited = {
            if let Ok(mut guard) = handle.child.lock() {
                if let Some(ch) = guard.as_mut() {
                    ch.try_wait().ok().flatten()
                } else {
                    None
                }
            } else {
                None
            }
        };
        if let Some(status) = exited {
            if status.code() == Some(0) && is_backend_healthy().await {
                handle.owned.store(false, Ordering::SeqCst);
                return Ok(false);
            }
            return Err(format!(
                "后端进程提前退出（exit={status}），请查看日志：{}",
                log_path.display()
            ));
        }
    }

    Err(format!(
        "等待统一后端 9900 就绪超时，请查看日志：{}",
        log_path.display()
    ))
}
