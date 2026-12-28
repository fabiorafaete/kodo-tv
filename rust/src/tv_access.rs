//! Decides which devices may talk to the local server.
//!
//! The phone itself (loopback) always can. Other devices only while the person has TV mode on, and
//! only when they were opened by the app, i.e. they carry the session code.

use std::net::SocketAddr;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use axum::body::Body;
use axum::extract::{ConnectInfo, Request, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::middleware::Next;
use axum::response::{Html, IntoResponse, Response};

use crate::proxy::AppState;

const COOKIE: &str = "kodo_tv=";
const MAX_WRONG_CODES: u32 = 30;

#[derive(Default)]
pub struct TvAccess {
    session: RwLock<Option<(String, String)>>,
    wrong_codes: AtomicU32,
    last_seen: AtomicU64,
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or_default()
}

impl TvAccess {
    pub fn set(&self, code: &str, dlna_token: &str) {
        *self.session.write().expect("access lock") =
            (!code.is_empty()).then(|| (code.to_string(), dlna_token.to_string()));
        self.wrong_codes.store(0, Ordering::Relaxed);
        self.last_seen.store(now_secs(), Ordering::Relaxed);
    }

    pub fn idle_seconds(&self) -> u64 {
        now_secs().saturating_sub(self.last_seen.load(Ordering::Relaxed))
    }

    pub fn touch(&self) {
        self.last_seen.store(now_secs(), Ordering::Relaxed);
    }

    fn check(&self, path: &str, headers: &HeaderMap) -> Decision {
        let guard = self.session.read().expect("access lock");
        let Some((code, dlna_token)) = guard.as_ref() else {
            return Decision::Deny;
        };
        if !dlna_token.is_empty()
            && path
                .strip_prefix("/dlna/")
                .and_then(|rest| rest.split('/').next())
                == Some(dlna_token.as_str())
        {
            return Decision::Allow;
        }
        let has_cookie = headers
            .get_all(header::COOKIE)
            .iter()
            .filter_map(|v| v.to_str().ok())
            .flat_map(|v| v.split(';'))
            .any(|pair| pair.trim().strip_prefix(COOKIE) == Some(code.as_str()));
        if has_cookie {
            return Decision::Allow;
        }
        // The address the app opens is http://phone:port/<code>
        let candidate = path.trim_matches('/');
        let looks_like_code =
            candidate.len() == code.len() && candidate.bytes().all(|b| b.is_ascii_digit());
        if looks_like_code && self.wrong_codes.load(Ordering::Relaxed) < MAX_WRONG_CODES {
            if candidate == code {
                return Decision::SignIn(code.clone());
            }
            self.wrong_codes.fetch_add(1, Ordering::Relaxed);
        }
        Decision::Deny
    }
}

enum Decision {
    Allow,
    SignIn(String),
    Deny,
}

pub async fn guard(
    State(state): State<Arc<AppState>>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    request: Request,
    next: Next,
) -> Response {
    if peer.ip().is_loopback() {
        return next.run(request).await;
    }
    match state.access.check(request.uri().path(), request.headers()) {
        Decision::Allow => {
            state.access.touch();
            next.run(request).await
        }
        Decision::SignIn(code) => {
            state.access.touch();
            state.emit(serde_json::json!({ "type": "connected", "ip": peer.ip().to_string() }));
            Response::builder()
                .status(StatusCode::FOUND)
                .header(header::LOCATION, "/")
                .header(
                    header::SET_COOKIE,
                    format!("{COOKIE}{code}; Path=/; HttpOnly; SameSite=Lax"),
                )
                .body(Body::empty())
                .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
        }
        Decision::Deny => (StatusCode::FORBIDDEN, Html(DENIED_HTML)).into_response(),
    }
}

const DENIED_HTML: &str = "<!DOCTYPE html><html lang=\"pt-BR\"><meta charset=\"utf-8\"><title>Kodo TV</title>\
<body style=\"background:#101114;color:#f2f2f5;font:28px sans-serif;padding:12vh 10vw\">\
<h1>Abra pelo celular</h1><p>No app Kodo TV, toque em \"Usar na TV\" e escolha esta TV.</p></body></html>";
