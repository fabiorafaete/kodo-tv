//! What stands between the phone's own player and the provider. Only this phone reaches it.

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::extract::{Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::Router;
use futures_util::StreamExt;
use reqwest::Client;
use serde::Deserialize;
use tokio::task::JoinHandle;

use crate::http_client::{build_http_client, fetch_playlist, send_again_if_lost};
use crate::parser::rewrite_hls_playlist;
use crate::steady;

/// The first tries come quickly, as the previous video usually stops counting right away.
const OPEN_RETRIES: [Duration; 4] = [
    Duration::from_millis(300),
    Duration::from_secs(1),
    Duration::from_secs(2),
    Duration::from_secs(4),
];

/// Asking again only helps when the refusals come quickly.
const OPEN_PATIENCE: Duration = Duration::from_secs(15);

const ADDRESS_LIFETIME: Duration = Duration::from_secs(300);
const MAX_ADDRESSES: usize = 32;

pub struct AppState {
    pub http_client: Client,
    addresses: Mutex<HashMap<String, (String, Instant)>>,
}

impl Default for AppState {
    fn default() -> Self {
        Self { http_client: build_http_client(), addresses: Mutex::default() }
    }
}

impl AppState {
    /// Where `url` led to a moment ago, which spares a seek the provider's chain of redirects.
    fn known_address(&self, url: &str) -> Option<String> {
        let addresses = self.addresses.lock().expect("address lock");
        let (address, since) = addresses.get(url)?;
        (since.elapsed() < ADDRESS_LIFETIME).then(|| address.clone())
    }

    fn remember_address(&self, url: &str, address: &str) {
        let mut addresses = self.addresses.lock().expect("address lock");
        if addresses.len() >= MAX_ADDRESSES {
            addresses.clear();
        }
        addresses.insert(url.to_string(), (address.to_string(), Instant::now()));
    }

    fn forget_address(&self, url: &str) {
        self.addresses.lock().expect("address lock").remove(url);
    }
}

#[derive(Deserialize)]
struct StreamQuery {
    target: Option<String>,
}

pub fn build_router(state: Arc<AppState>) -> Router {
    Router::new().route("/proxy", get(proxy_direct)).with_state(state)
}

pub async fn start_server(
    bind_addr: &str,
    state: Arc<AppState>,
) -> Result<(SocketAddr, JoinHandle<()>), String> {
    let listener = tokio::net::TcpListener::bind(bind_addr)
        .await
        .map_err(|e| format!("bind {bind_addr} failed: {e}"))?;
    let addr = listener
        .local_addr()
        .map_err(|e| format!("local_addr failed: {e}"))?;
    let app = build_router(state);
    let handle = tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    Ok((addr, handle))
}

async fn proxy_direct(
    State(state): State<Arc<AppState>>,
    Query(query): Query<StreamQuery>,
    headers: HeaderMap,
) -> Response {
    let Some(target_url) = query.target else {
        return (StatusCode::BAD_REQUEST, "Missing target").into_response();
    };
    // The phone's player sends the playlist's own User-Agent; many servers only accept that one.
    let user_agent = headers
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    proxy_target_url(state, &target_url, user_agent.as_deref(), &headers).await
}

async fn proxy_target_url(
    state: Arc<AppState>,
    target_url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Response {
    if !target_url.contains(".m3u8") {
        return pipe_or_playlist(&state, target_url, user_agent, headers).await;
    }
    // The player picks quality, audio and subtitles by itself, so it gets the whole playlist.
    match fetch_playlist(&state.http_client, target_url, user_agent, 3).await {
        Ok((final_url, playlist)) => serve_hls_playlist(&playlist, &final_url),
        Err(_) => (StatusCode::BAD_GATEWAY, "Upstream playlist unavailable").into_response(),
    }
}

/// Seeks go straight to where the file was found last time, falling back to its own address.
async fn open_remembering(
    state: &AppState,
    target_url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Option<reqwest::Response> {
    let seeks = headers.contains_key(header::RANGE);
    if let Some(known) = state.known_address(target_url).filter(|_| seeks) {
        let response = open_upstream(state, &known, user_agent, headers).await;
        if let Some(response) = response.filter(|r| r.status() == StatusCode::PARTIAL_CONTENT) {
            return Some(response);
        }
        state.forget_address(target_url);
    }
    let response = open_upstream(state, target_url, user_agent, headers).await?;
    if response.status() == StatusCode::PARTIAL_CONTENT && response.url().as_str() != target_url {
        state.remember_address(target_url, response.url().as_str());
    }
    Some(response)
}

async fn open_upstream(
    state: &AppState,
    target_url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Option<reqwest::Response> {
    let mut req = state.http_client.get(target_url);
    if let Some(range) = headers.get(header::RANGE) {
        req = req.header(header::RANGE, range);
    }
    if let Some(ua) = user_agent {
        req = req.header(header::USER_AGENT, ua);
    }
    send_again_if_lost(req).await.ok()
}

/// Providers refuse for a moment while the previous video still counts as open.
async fn open_patiently(
    state: &AppState,
    url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Option<reqwest::Response> {
    let started = Instant::now();
    for wait in OPEN_RETRIES {
        let response = open_remembering(state, url, user_agent, headers).await;
        let status = response.as_ref().map(|r| r.status());
        let is_final = status.is_some_and(|s| {
            s.is_success() || s == StatusCode::NOT_FOUND || s == StatusCode::RANGE_NOT_SATISFIABLE
        });
        if is_final || started.elapsed() > OPEN_PATIENCE {
            return response;
        }
        // An answer that is not read would keep that connection busy.
        drop(response);
        tokio::time::sleep(wait).await;
    }
    open_remembering(state, url, user_agent, headers).await
}

/// Some servers answer an address without `.m3u8` with a playlist; it needs rewriting too.
async fn pipe_or_playlist(
    state: &Arc<AppState>,
    target_url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Response {
    match open_delivering(state, target_url, user_agent, headers).await {
        Some((upstream, None)) if is_playlist(&upstream) => {
            playlist_response(upstream).await
        }
        Some((upstream, Some(first))) if steady::is_live(&upstream, &first) => {
            live_response(state.clone(), target_url, user_agent, upstream, first)
        }
        Some((upstream, first)) => pipe_response(upstream, first),
        None => (StatusCode::BAD_GATEWAY, "Upstream stream failed").into_response(),
    }
}

/// Opens a video and waits for its first bytes. Some providers refuse an account that is still busy
/// with a successful answer that has nothing in it, which a player takes for an unknown format.
async fn open_delivering(
    state: &AppState,
    url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Option<(reqwest::Response, Option<bytes::Bytes>)> {
    let started = Instant::now();
    let mut waits = OPEN_RETRIES.into_iter();
    loop {
        let mut upstream = open_patiently(state, url, user_agent, headers).await?;
        if !upstream.status().is_success() || is_playlist(&upstream) || is_subtitle(&upstream) {
            return Some((upstream, None));
        }
        if let Ok(Some(first)) = upstream.chunk().await {
            return Some((upstream, Some(first)));
        }
        // Closed before asking again, as many accounts allow a single connection.
        drop(upstream);
        if started.elapsed() > OPEN_PATIENCE {
            return None;
        }
        tokio::time::sleep(waits.next()?).await;
    }
}

/// Subtitles may well be empty. An empty page is a refusal like any other.
fn is_subtitle(upstream: &reqwest::Response) -> bool {
    upstream
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::to_ascii_lowercase)
        .is_some_and(|v| v.starts_with("text/") && !v.starts_with("text/html"))
}

fn is_playlist(upstream: &reqwest::Response) -> bool {
    upstream.status().is_success()
        && upstream
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v.to_ascii_lowercase().contains("mpegurl"))
}

async fn playlist_response(upstream: reqwest::Response) -> Response {
    let final_url = upstream.url().to_string();
    match upstream.text().await {
        Ok(playlist) => serve_hls_playlist(&playlist, &final_url),
        Err(_) => (StatusCode::BAD_GATEWAY, "Upstream playlist unavailable").into_response(),
    }
}

fn response_head(upstream: &reqwest::Response) -> axum::http::response::Builder {
    let status = StatusCode::from_u16(upstream.status().as_u16()).unwrap_or(StatusCode::OK);
    let mut builder = Response::builder().status(status);
    for h in [
        header::CONTENT_TYPE,
        header::CONTENT_LENGTH,
        header::CONTENT_RANGE,
        header::ACCEPT_RANGES,
    ] {
        if let Some(val) = upstream.headers().get(&h) {
            builder = builder.header(h, val);
        }
    }
    builder
}

fn live_response(
    state: Arc<AppState>,
    target_url: &str,
    user_agent: Option<&str>,
    upstream: reqwest::Response,
    first: bytes::Bytes,
) -> Response {
    let builder = response_head(&upstream);
    let (url, user_agent) = (target_url.to_string(), user_agent.map(str::to_string));
    let channel = steady::channel(upstream, first, move || {
        let (state, url, user_agent) = (state.clone(), url.clone(), user_agent.clone());
        Box::pin(async move {
            open_delivering(&state, &url, user_agent.as_deref(), &HeaderMap::new())
                .await
                .filter(|(upstream, first)| first.as_ref().is_some_and(|f| steady::is_live(upstream, f)))
        })
    });
    builder
        .body(Body::from_stream(channel))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

fn pipe_response(upstream: reqwest::Response, first: Option<bytes::Bytes>) -> Response {
    let builder = response_head(&upstream);
    let byte_stream = futures_util::stream::iter(first.map(Ok))
        .chain(upstream.bytes_stream())
        .map(|chunk| chunk.map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e)));
    builder
        .body(Body::from_stream(byte_stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

fn serve_hls_playlist(playlist: &str, base_url: &str) -> Response {
    let rewritten = rewrite_hls_playlist(playlist, base_url, "/proxy");
    ([(header::CONTENT_TYPE, "application/vnd.apple.mpegurl")], rewritten).into_response()
}
