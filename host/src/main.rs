#![windows_subsystem = "windows"]

use hmac::{Hmac, Mac};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::env;
use std::error::Error;
use std::fs;
use std::io::{self, Read};
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};
use wait_timeout::ChildExt;

type Failure = Box<dyn Error + Send + Sync>;
const CREATE_NO_WINDOW: u32 = 0x08000000;
const PYTHON: &str = r"C:\Program Files\HomeLab\AWAC\Runtime\Scripts\pythonw.exe";
const BRIDGE: &str = r"C:\Program Files\HomeLab\AWAC\Desktop\Client\bridge.py";
const TAILSCALE: &str = r"C:\Program Files\Tailscale\tailscale.exe";
const ACTIONS: &[&str] = &[
    "normal",
    "maintenance",
    "acquire",
    "release",
    "ai-enable",
    "ai-disable",
    "residency-load",
    "residency-load-64k",
    "residency-load-128k",
    "residency-load-qwen4",
    "residency-load-qwen4-64k",
    "residency-unload",
    "residency-load-rp",
    "residency-load-rp-mtp1",
    "residency-load-rp-mtp2",
    "residency-load-rp-mtp3",
    "residency-load-rp-mtp4",
];

fn hidden_json(program: &str, args: &[&str], timeout: Duration) -> Result<Value, Failure> {
    let mut process = Command::new(program)
        .args(args)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let stdout = process.stdout.take().expect("piped stdout");
    let reader = thread::spawn(move || {
        let mut data = Vec::new();
        stdout.take(128 * 1024).read_to_end(&mut data)?;
        Ok::<_, io::Error>(data)
    });
    if process.wait_timeout(timeout)?.is_none() {
        let _ = process.kill();
        let _ = process.wait();
        return Err(io::Error::new(io::ErrorKind::TimedOut, "AWAC command timed out").into());
    }
    let data = reader
        .join()
        .map_err(|_| io::Error::other("AWAC output reader failed"))??;
    Ok(serde_json::from_slice(&data)?)
}

struct Host {
    directory: PathBuf,
    origin: String,
    login: String,
    secret: String,
    session: String,
    observation: Mutex<Option<(Instant, Arc<Value>)>>,
    command: Mutex<Value>,
}

impl Host {
    fn new(directory: PathBuf) -> Result<Self, Failure> {
        let tailnet = hidden_json(TAILSCALE, &["status", "--json"], Duration::from_secs(8))?;
        let user_id = tailnet["Self"]["UserID"]
            .as_u64()
            .ok_or("Missing Tailscale user")?;
        let login = tailnet["User"][user_id.to_string()]["LoginName"]
            .as_str()
            .filter(|login| !login.is_empty())
            .ok_or("Missing Tailscale login")?;
        let name = tailnet["Self"]["DNSName"]
            .as_str()
            .filter(|name| !name.is_empty())
            .ok_or("Missing Tailscale DNS name")?;
        let secret = fs::read_to_string(
            PathBuf::from(env::var("LOCALAPPDATA")?).join(r"AWAC\Mobile\access-key.txt"),
        )?;
        let secret = secret.trim();
        if secret.len() < 32
            || secret.len() > 80
            || !secret
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || b"_+/=-".contains(&byte))
        {
            return Err("Invalid AWAC mobile access key".into());
        }
        let mut mac = Hmac::<Sha256>::new_from_slice(secret.as_bytes())?;
        mac.update(b"awac-web-session");
        let session = format!("{:x}", mac.finalize().into_bytes());
        Ok(Self {
            directory,
            origin: format!("https://{}:9443", name.trim_end_matches('.')),
            login: login.to_owned(),
            secret: secret.to_owned(),
            session,
            observation: Mutex::new(None),
            command: Mutex::new(Value::Null),
        })
    }

    fn bridge(&self, args: &[&str], seconds: u64) -> Result<Value, Failure> {
        let mut command = vec!["-I", "-B", BRIDGE];
        command.extend_from_slice(args);
        let result = hidden_json(PYTHON, &command, Duration::from_secs(seconds))?;
        if !result.is_object() {
            return Err("Invalid response from AWAC bridge".into());
        }
        Ok(result)
    }

    fn observe(&self) -> Arc<Value> {
        let mut cache = lock(&self.observation);
        if let Some((time, status)) = cache.as_ref()
            && time.elapsed() < Duration::from_secs(3)
        {
            return Arc::clone(status);
        }
        let result = self
            .bridge(&["observe"], 8)
            .unwrap_or_else(|_| json!({"state": "Disconnected", "ready": false, "details": {}}));
        let result = Arc::new(result);
        *cache = Some((Instant::now(), Arc::clone(&result)));
        result
    }

    fn queue(self: &Arc<Self>, action: String) -> (u16, Value) {
        let mut state = lock(&self.command);
        if state["pending"] == true {
            return (
                409,
                json!({"message": "An AWAC request is already pending."}),
            );
        }
        let pending = json!({
            "pending": true, "message": "Waiting for AWAC to acknowledge the request."
        });
        *state = pending.clone();
        drop(state);
        let host = Arc::clone(self);
        thread::spawn(move || {
            let seconds = match action.as_str() {
                "ai-enable" | "ai-disable" => 615,
                "normal" | "maintenance" | "acquire" | "release" => 375,
                _ => 105,
            };
            let result = host.bridge(&["command", &action], seconds).unwrap_or_else(|_| {
                json!({"ok": false, "message": "Request unconfirmed. Check the controller before retrying."})
            });
            *lock(&host.command) = result;
        });
        (202, pending)
    }

    fn events(&self, previous: &str) -> Value {
        let start = Instant::now();
        loop {
            let status = self.observe();
            let state = status["state"].as_str().unwrap_or("Disconnected");
            let ai = status["details"]["AI availability"]
                .as_str()
                .unwrap_or("Unavailable");
            let model = status["residency"]["state"]
                .as_str()
                .unwrap_or("unavailable");
            let residency = &status["residency"];
            let label = if matches!(residency["profile"].as_str(), Some("rp" | "rp-intel"))
                || residency["target"] == "rp"
            {
                "12B"
            } else if residency["qwen4"] == true {
                "35B"
            } else if residency["profile"] == "large" || residency["target"] == "large" {
                "27B"
            } else {
                "Secondary model"
            };
            let summary = format!("Controller {state} · AI {ai} · {label} {model}");
            let id = digest(summary.as_bytes());
            if previous != id || start.elapsed() >= Duration::from_secs(22) {
                return json!({"id": id, "summary": summary});
            }
            thread::sleep(Duration::from_secs(3));
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|error| error.into_inner())
}

fn digest(data: &[u8]) -> String {
    format!("{:x}", Sha256::digest(data))
}

fn header<'a>(request: &'a Request, name: &'static str) -> Option<&'a str> {
    let mut matches = request
        .headers()
        .iter()
        .filter(|header| header.field.equiv(name));
    let value = matches.next()?.value.as_str();
    matches.next().is_none().then_some(value)
}

fn equal(left: &str, right: &str) -> bool {
    bool::from(left.as_bytes().ct_eq(right.as_bytes()))
}

fn answer(request: Request, code: u16, content_type: &str, body: Vec<u8>, cookie: Option<String>) {
    let mut response = Response::from_data(body).with_status_code(StatusCode(code));
    for (name, value) in [
        ("Content-Type", content_type),
        ("Cache-Control", "no-store"),
        ("X-Content-Type-Options", "nosniff"),
        ("X-Frame-Options", "DENY"),
        ("Referrer-Policy", "no-referrer"),
    ] {
        response.add_header(Header::from_bytes(name, value).expect("valid response header"));
    }
    if let Some(value) = cookie {
        response.add_header(Header::from_bytes("Set-Cookie", value).expect("valid cookie"));
    }
    let _ = request.respond(response);
}

fn reply(request: Request, code: u16, data: Value) {
    answer(
        request,
        code,
        "application/json; charset=utf-8",
        data.to_string().into_bytes(),
        None,
    );
}

fn handle(mut request: Request, host: &Arc<Host>) {
    if header(&request, "Tailscale-User-Login") != Some(host.login.as_str()) {
        reply(
            request,
            403,
            json!({"message": "Use the AWAC owner's Tailscale account."}),
        );
        return;
    }
    let token = header(&request, "Authorization").and_then(|auth| auth.strip_prefix("Bearer "));
    let session = header(&request, "Cookie").and_then(|cookies| {
        cookies
            .split(';')
            .find_map(|cookie| cookie.trim().strip_prefix("awac_session="))
    });
    if !token.is_some_and(|token| equal(token, &host.secret))
        && !session.is_some_and(|session| equal(session, &host.session))
    {
        reply(
            request,
            401,
            json!({"message": "Sign in to AWAC on your phone."}),
        );
        return;
    }
    let (path, query) = request.url().split_once('?').unwrap_or((request.url(), ""));
    let (path, query) = (path.to_owned(), query.to_owned());
    match (request.method(), path.as_str()) {
        (&Method::Post, "/api/session") => {
            let cookie = format!(
                "awac_session={}; Path=/; Secure; HttpOnly; SameSite=Strict",
                host.session
            );
            answer(
                request,
                200,
                "application/json; charset=utf-8",
                b"{}".to_vec(),
                Some(cookie),
            );
        }
        (&Method::Get, "/" | "/api/frontend") => {
            let Ok(page) = fs::read(host.directory.join("dashboard.html")) else {
                reply(
                    request,
                    503,
                    json!({"message": "AWAC dashboard unavailable."}),
                );
                return;
            };
            let hash = digest(&page);
            if path == "/api/frontend" {
                reply(request, 200, json!({"sha256": hash}));
            } else if query
                .strip_prefix("sha256=")
                .is_some_and(|expected| expected != hash)
            {
                reply(
                    request,
                    409,
                    json!({"message": "Dashboard changed during download."}),
                );
            } else {
                answer(request, 200, "text/html; charset=utf-8", page, None);
            }
        }
        (&Method::Get, "/api/status") => {
            let mut status = host.observe().as_ref().clone();
            status["command"] = lock(&host.command).clone();
            reply(request, 200, status);
        }
        (&Method::Get, "/api/events") => {
            reply(
                request,
                200,
                host.events(query.strip_prefix("after=").unwrap_or("")),
            );
        }
        (&Method::Post, "/api/command") => {
            if header(&request, "Origin") != Some(host.origin.as_str()) {
                reply(
                    request,
                    403,
                    json!({"message": "The request must originate from the AWAC dashboard."}),
                );
                return;
            }
            let action = if request
                .body_length()
                .is_some_and(|length| (1..=256).contains(&length))
                && header(&request, "Transfer-Encoding").is_none()
                && header(&request, "Content-Type") == Some("application/json")
            {
                serde_json::from_reader::<_, Value>(request.as_reader())
                    .ok()
                    .and_then(|body| body["action"].as_str().map(str::to_owned))
            } else {
                None
            };
            if let Some(action) = action.filter(|action| ACTIONS.contains(&action.as_str())) {
                let (code, data) = host.queue(action);
                reply(request, code, data);
            } else {
                reply(
                    request,
                    400,
                    json!({"message": "Unsupported controller command."}),
                );
            }
        }
        _ => reply(request, 404, json!({})),
    }
}

fn run(directory: &Path) -> Result<(), Failure> {
    let port = match env::args().nth(1) {
        Some(port) => port.parse::<u16>()?,
        None => 28895,
    };
    let host = Arc::new(Host::new(directory.to_path_buf())?);
    let server = Arc::new(Server::http(("127.0.0.1", port))?);
    // Bound the number of concurrent requests, including long-polling phones.
    for _ in 0..7 {
        let server = Arc::clone(&server);
        let host = Arc::clone(&host);
        thread::spawn(move || {
            for request in server.incoming_requests() {
                handle(request, &host);
            }
        });
    }
    for request in server.incoming_requests() {
        handle(request, &host);
    }
    Err("AWAC loopback listener stopped".into())
}

fn main() -> std::process::ExitCode {
    let Ok(executable) = env::current_exe() else {
        return std::process::ExitCode::FAILURE;
    };
    let Some(directory) = executable.parent() else {
        return std::process::ExitCode::FAILURE;
    };
    match run(directory) {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(error) => {
            let _ = fs::write(
                directory.join("awac-mobile-error.log"),
                format!("{error}\n"),
            );
            std::process::ExitCode::FAILURE
        }
    }
}
