use std::collections::{HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::{Arc, Condvar, Mutex, RwLock};
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::extract::ws::{Message, WebSocket};
use axum::extract::{ConnectInfo, Path, Query, State, WebSocketUpgrade};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{Html, IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use futures_util::StreamExt;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use tokio::sync::{broadcast, oneshot};
use tokio::task::JoinHandle;
use tower_http::cors::CorsLayer;

use crate::continue_watching::ContinueWatchingStore;
use crate::dlna;
use crate::relay::{self, Relays, Source};
use crate::http_client::{build_http_client, fetch_playlist, fetch_text_with_retry, send_again_if_lost};
use crate::models::{
    Channel, ContentKind, ContinueWatchingEntry, ParsedCatalog, TvCapabilities, TvSyncEvent,
};
use crate::parser::{parse_hls_master_variants, rewrite_hls_playlist};
use crate::quality::select_best_variant;
use crate::tv_access::{guard, TvAccess};
use crate::tv_player;
use crate::tv_library::{parse_episodes, series_info_url, series_of, CategoryCount, Filter, Kind, TvItem, TvLibrary};

const TV_UI_HTML: &str = include_str!("tv_ui.html");
const HLS_JS: &str = include_str!("web/hls.min.js");
const MPEGTS_JS: &str = include_str!("web/mpegts.min.js");
const MAX_PENDING_EVENTS: usize = 256;
/// The first tries come quickly, as the previous video usually stops counting right away.
const OPEN_RETRIES: [Duration; 4] = [
    Duration::from_millis(300),
    Duration::from_secs(1),
    Duration::from_secs(2),
    Duration::from_secs(4),
];

/// Asking again only helps when the refusals come quickly.
const OPEN_PATIENCE: Duration = Duration::from_secs(15);

pub struct AppState {
    pub catalog: RwLock<ParsedCatalog>,
    pub continue_store: RwLock<ContinueWatchingStore>,
    pub tv_capabilities: RwLock<TvCapabilities>,
    pub preferred_height: RwLock<Option<u32>>,
    pub sync_tx: broadcast::Sender<TvSyncEvent>,
    pub http_client: Client,
    pub library: RwLock<TvLibrary>,
    pub access: TvAccess,
    pub relays: Relays,
    events: Mutex<VecDeque<String>>,
    events_ready: Condvar,
    discovery: Mutex<Option<JoinHandle<()>>>,
}

impl AppState {
    pub fn new(catalog: ParsedCatalog) -> Self {
        let (sync_tx, _) = broadcast::channel(64);
        Self {
            catalog: RwLock::new(catalog),
            continue_store: RwLock::new(ContinueWatchingStore::new()),
            tv_capabilities: RwLock::new(TvCapabilities::default()),
            preferred_height: RwLock::new(None),
            sync_tx,
            http_client: build_http_client(),
            library: RwLock::new(TvLibrary::default()),
            access: TvAccess::default(),
            relays: Relays::default(),
            events: Mutex::new(VecDeque::new()),
            events_ready: Condvar::new(),
            discovery: Mutex::new(None),
        }
    }

    /// Opens the server to TVs holding `code`, or closes it when `code` is empty.
    /// Must run inside the Tokio runtime.
    pub fn set_tv_access(&self, code: &str, dlna_token: &str, ip: Option<Ipv4Addr>, port: u16) {
        self.access.set(code, dlna_token);
        let mut discovery = self.discovery.lock().expect("discovery lock");
        if let Some(previous) = discovery.take() {
            previous.abort();
        }
        if let (false, false, Some(ip)) = (code.is_empty(), dlna_token.is_empty(), ip) {
            *discovery = dlna::spawn_discovery(ip, port, dlna_token.to_string()).ok();
        }
    }

    pub fn idle_seconds(&self) -> u64 {
        self.access.idle_seconds()
    }

    pub fn set_library(&self, mut library: TvLibrary) {
        {
            let mut current = self.library.write().expect("library lock");
            // Episodes are not part of the app's export; the one being watched must stay valid.
            library.adopt_episodes(&mut current);
            *current = library;
        }
        let _ = self.sync_tx.send(TvSyncEvent::LibraryUpdated);
    }

    pub fn find_item(&self, id: &str) -> Option<TvItem> {
        self.library.read().expect("library lock").get(id).cloned()
    }

    /// Tells the app about something done on the TV.
    pub(crate) fn emit(&self, event: serde_json::Value) {
        let mut events = self.events.lock().expect("events lock");
        if events.len() >= MAX_PENDING_EVENTS {
            events.pop_front();
        }
        events.push_back(event.to_string());
        self.events_ready.notify_one();
    }

    pub fn next_event(&self, timeout: Duration) -> Option<String> {
        let events = self.events.lock().expect("events lock");
        let (mut events, _) = self
            .events_ready
            .wait_timeout_while(events, timeout, |e| e.is_empty())
            .expect("events lock");
        events.pop_front()
    }

    /// Episodes are only known by the IPTV server, so they are fetched when a series is opened.
    pub async fn episodes(&self, series_id: &str) -> Result<Vec<TvItem>, StatusCode> {
        let series = self.find_item(series_id).ok_or(StatusCode::NOT_FOUND)?;
        let url = series_info_url(&series.url).ok_or(StatusCode::NOT_FOUND)?;
        let json = fetch_text_with_retry(&self.http_client, &url, 2)
            .await
            .map_err(|_| StatusCode::BAD_GATEWAY)?;
        let mut library = self.library.write().expect("library lock");
        let episodes = parse_episodes(&json, &series)
            .into_iter()
            .map(|episode| library.adopt_episode(episode))
            .collect();
        Ok(episodes)
    }
}

#[derive(Serialize)]
struct HomeResponse {
    accent: Option<String>,
    live: usize,
    movies: usize,
    series: usize,
    continue_watching: Vec<TvItem>,
    favorites: Vec<TvItem>,
    favorites_total: usize,
    /// Categories by kind; the TV asks for their items as they come into view.
    categories: HomeCategories,
}

#[derive(Serialize)]
struct HomeCategories {
    movie: Vec<CategoryCount>,
    series: Vec<CategoryCount>,
    live: Vec<CategoryCount>,
}

#[derive(Serialize)]
struct ItemsResponse {
    total: usize,
    items: Vec<TvItem>,
}

#[derive(Deserialize)]
struct ItemsQuery {
    kind: Option<String>,
    cat: Option<String>,
    q: Option<String>,
    fav: Option<u8>,
    offset: Option<usize>,
    limit: Option<usize>,
}

#[derive(Deserialize)]
struct ProgressRequest {
    position_ms: u64,
    duration_ms: u64,
}

async fn tv_home(State(state): State<Arc<AppState>>) -> Json<HomeResponse> {
    let library = state.library.read().expect("library lock");
    let favorites = Filter { favorites: true, ..Default::default() };
    let (favorites_total, favorites) = library.select(&favorites, 0, 30);
    Json(HomeResponse {
        accent: library.accent.clone(),
        live: library.count(Kind::Live),
        movies: library.count(Kind::Movie),
        series: library.count(Kind::Series),
        continue_watching: library.continue_watching(),
        favorites,
        favorites_total,
        categories: HomeCategories {
            movie: library.categories(Kind::Movie),
            series: library.categories(Kind::Series),
            live: library.categories(Kind::Live),
        },
    })
}

async fn tv_categories(
    State(state): State<Arc<AppState>>,
    Path(kind): Path<String>,
) -> Result<Json<Vec<CategoryCount>>, StatusCode> {
    let kind = Kind::parse(&kind).ok_or(StatusCode::NOT_FOUND)?;
    Ok(Json(state.library.read().expect("library lock").categories(kind)))
}

async fn tv_items(
    State(state): State<Arc<AppState>>,
    Query(query): Query<ItemsQuery>,
) -> Json<ItemsResponse> {
    let filter = Filter {
        kind: query.kind.as_deref().and_then(Kind::parse),
        category: query.cat.as_deref(),
        query: query.q.as_deref(),
        favorites: query.fav == Some(1),
    };
    let library = state.library.read().expect("library lock");
    let (total, items) = library.select(
        &filter,
        query.offset.unwrap_or(0),
        query.limit.unwrap_or(60).min(200),
    );
    Json(ItemsResponse { total, items })
}

async fn tv_episodes(
    State(state): State<Arc<AppState>>,
    Path(id): Path<String>,
) -> Result<Json<Vec<TvItem>>, StatusCode> {
    state.episodes(&id).await.map(Json)
}

async fn tv_zap(
    State(state): State<Arc<AppState>>,
    Path(number): Path<u32>,
) -> Result<Json<TvItem>, StatusCode> {
    let library = state.library.read().expect("library lock");
    library.by_number(number).cloned().map(Json).ok_or(StatusCode::NOT_FOUND)
}

/// Whether the provider delivered the video, so the page can tell why it did not play.
async fn tv_reached(
    State(state): State<Arc<AppState>>,
    Path(id): Path<String>,
) -> Json<serde_json::Value> {
    Json(serde_json::json!({ "reached": state.relays.was_reached(&id) }))
}

async fn tv_favorite(
    State(state): State<Arc<AppState>>,
    Path(id): Path<String>,
) -> Result<Json<TvItem>, StatusCode> {
    let item = {
        let mut library = state.library.write().expect("library lock");
        let item = library.get_mut(&id).ok_or(StatusCode::NOT_FOUND)?;
        if item.kind == Kind::Episode {
            return Err(StatusCode::BAD_REQUEST);
        }
        item.favorite = !item.favorite;
        item.clone()
    };
    state.emit(serde_json::json!({ "type": "favorite", "id": id, "value": item.favorite }));
    Ok(Json(item))
}

async fn tv_played(State(state): State<Arc<AppState>>, Path(id): Path<String>) -> StatusCode {
    // The app knows series, not their episodes.
    let id = series_of(&id).unwrap_or(&id);
    state.emit(serde_json::json!({ "type": "played", "id": id }));
    StatusCode::NO_CONTENT
}

async fn tv_progress(
    State(state): State<Arc<AppState>>,
    Path(id): Path<String>,
    Json(progress): Json<ProgressRequest>,
) -> StatusCode {
    let event = {
        let mut library = state.library.write().expect("library lock");
        if !library.update_progress(&id, progress.position_ms, progress.duration_ms) {
            return StatusCode::NOT_FOUND;
        }
        let item = library.get(&id).expect("just updated");
        let mut event = serde_json::json!({
            "type": "progress", "id": id, "url": item.url, "position_ms": item.position_ms
        });
        if let Some(series) = series_of(&id).and_then(|s| library.get(s)) {
            let current = series.current_episode.as_ref().and_then(|e| library.get(e));
            event["series"] = series.id.clone().into();
            event["episode"] = current.map_or(serde_json::Value::Null, |e| {
                serde_json::json!({
                    "id": e.id.split_once('e').map(|(_, id)| id),
                    "extension": e.url.rsplit_once('.').map(|(_, extension)| extension),
                    "number": e.number.map(|n| n.to_string()),
                    "title": e.name,
                })
            });
        }
        event
    };
    state.emit(event);
    StatusCode::NO_CONTENT
}

async fn script(body: &'static str) -> Response {
    (
        [
            (header::CONTENT_TYPE, "application/javascript; charset=utf-8"),
            (header::CACHE_CONTROL, "public, max-age=604800"),
        ],
        body,
    )
        .into_response()
}

#[derive(Serialize)]
struct StateResponse {
    categories: Vec<crate::models::Category>,
    channels: Vec<Channel>,
    movies: Vec<crate::models::VodItem>,
    series: Vec<crate::models::SeriesItem>,
    continue_watching: Vec<ContinueWatchingEntry>,
    tv_capabilities: TvCapabilities,
    preferred_height: Option<u32>,
}

#[derive(Deserialize)]
struct QualityRequest {
    preferred_height: Option<u32>,
}

#[derive(Deserialize)]
struct StreamQuery {
    target: Option<String>,
}

pub fn build_router(state: Arc<AppState>) -> Router {
    Router::new()
        .route("/", get(serve_tv_ui))
        .route("/web/hls-1.7.5.js", get(|| script(HLS_JS)))
        .route("/web/mpegts-1.8.2.js", get(|| script(MPEGTS_JS)))
        .route("/api/tv/home", get(tv_home))
        .route("/api/tv/ping", get(|| async { StatusCode::NO_CONTENT }))
        .route("/api/tv/categories/:kind", get(tv_categories))
        .route("/api/tv/items", get(tv_items))
        .route("/api/tv/episodes/:id", get(tv_episodes))
        .route("/api/tv/zap/:number", get(tv_zap))
        .route("/api/tv/reached/:id", get(tv_reached))
        .route("/api/tv/favorite/:id", post(tv_favorite))
        .route("/api/tv/played/:id", post(tv_played))
        .route("/api/tv/progress/:id", post(tv_progress))
        .route("/api/tv/player/:id", post(tv_player::play))
        .route("/api/state", get(get_state))
        .route("/api/continue", get(get_continue))
        .route("/api/progress", post(post_progress))
        .route("/api/tv/capabilities", post(post_tv_capabilities))
        .route("/api/quality", post(post_quality))
        .route("/api/zap/:number", post(post_zap_by_number))
        .route("/stream/:id", get(stream_media))
        .route("/proxy", get(proxy_direct))
        .route("/ws", get(ws_handler))
        .merge(dlna::routes())
        .layer(CorsLayer::permissive())
        .layer(axum::middleware::from_fn_with_state(state.clone(), guard))
        .with_state(state)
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
        let _ = axum::serve(
            listener,
            app.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .await;
    });
    Ok((addr, handle))
}

async fn serve_tv_ui() -> Html<&'static str> {
    Html(TV_UI_HTML)
}

async fn get_state(State(state): State<Arc<AppState>>) -> Json<StateResponse> {
    let cat = state.catalog.read().expect("catalog lock");
    let cw = state.continue_store.read().expect("cw lock").list_sorted();
    let tv = state.tv_capabilities.read().expect("tv lock").clone();
    let pref = *state.preferred_height.read().expect("pref lock");
    Json(StateResponse {
        categories: cat.categories.clone(),
        channels: cat.channels.clone(),
        movies: cat.movies.clone(),
        series: cat.series.clone(),
        continue_watching: cw,
        tv_capabilities: tv,
        preferred_height: pref,
    })
}

async fn get_continue(State(state): State<Arc<AppState>>) -> Json<Vec<ContinueWatchingEntry>> {
    let cw = state.continue_store.read().expect("cw lock").list_sorted();
    Json(cw)
}

async fn post_progress(
    State(state): State<Arc<AppState>>,
    Json(entry): Json<ContinueWatchingEntry>,
) -> Json<Vec<ContinueWatchingEntry>> {
    let series = state.catalog.read().expect("catalog lock").series.clone();
    let items = {
        let mut store = state.continue_store.write().expect("cw lock");
        store.update_progress(entry, &series);
        store.list_sorted()
    };
    let _ = state.sync_tx.send(TvSyncEvent::ContinueUpdated {
        items: items.clone(),
    });
    Json(items)
}

async fn post_tv_capabilities(
    State(state): State<Arc<AppState>>,
    Json(caps): Json<TvCapabilities>,
) -> StatusCode {
    *state.tv_capabilities.write().expect("tv lock") = caps;
    StatusCode::OK
}

fn format_quality_label(preferred_height: Option<u32>) -> String {
    preferred_height
        .map(|h| format!("{h}p"))
        .unwrap_or_else(|| "Auto".to_string())
}

async fn post_quality(
    State(state): State<Arc<AppState>>,
    Json(req): Json<QualityRequest>,
) -> Json<serde_json::Value> {
    *state.preferred_height.write().expect("pref lock") = req.preferred_height;
    let label = format_quality_label(req.preferred_height);
    let _ = state.sync_tx.send(TvSyncEvent::QualityChanged {
        preferred_height: req.preferred_height,
        selected_label: label.clone(),
    });
    Json(serde_json::json!({ "quality": label }))
}

async fn post_zap_by_number(
    State(state): State<Arc<AppState>>,
    Path(number): Path<u32>,
) -> Result<Json<Channel>, StatusCode> {
    let channel = {
        let cat = state.catalog.read().expect("catalog lock");
        cat.channels.iter().find(|c| c.number == number).cloned()
    }
    .ok_or(StatusCode::NOT_FOUND)?;

    let pref = *state.preferred_height.read().expect("pref lock");
    let quality_label = format_quality_label(pref);

    let _ = state.sync_tx.send(TvSyncEvent::NowPlaying {
        id: channel.id.clone(),
        kind: ContentKind::Live,
        title: channel.name.clone(),
        number: Some(channel.number),
        stream_path: format!("/stream/{}", channel.id),
        position_ms: 0,
        quality_label,
    });

    Ok(Json(channel))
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
    proxy_target_url(state, &target_url, "/proxy", user_agent.as_deref(), &headers).await
}

async fn stream_media(
    State(state): State<Arc<AppState>>,
    Path(id): Path<String>,
    Query(query): Query<StreamQuery>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
) -> Response {
    let item = state.find_item(&id);
    let user_agent = item.as_ref().and_then(|i| i.user_agent.clone());
    let whole_file = query.target.is_none();
    let target_url = if let Some(t) = query.target {
        t
    } else if let Some(item) = item {
        item.url
    } else {
        match find_stream_url(&state, &id) {
            Some(url) => url,
            None => return (StatusCode::NOT_FOUND, "Stream not found").into_response(),
        }
    };
    let proxy_prefix = format!("/stream/{id}");
    let user_agent = user_agent.as_deref();
    if target_url.contains(".m3u8") {
        if whole_file {
            // Frees the provider's connection held by whatever was playing before.
            drop(state.relays.begin(peer.ip(), &id, false));
        }
        let shared = state.clone();
        let response =
            proxy_target_url(state, &target_url, &proxy_prefix, user_agent, &headers).await;
        if whole_file {
            shared.relays.note(&id, response.status().is_success());
        }
        return response;
    }
    if whole_file {
        if let Some(response) = relay::resume(&state, peer.ip(), &id, &headers).await {
            return response;
        }
    }
    let opened =
        open_relay(&state, peer.ip(), &id, whole_file, &target_url, user_agent, &headers).await;
    let (upstream, cancelled) = match opened {
        Ok(opened) => opened,
        Err(status) => return status.into_response(),
    };
    if is_playlist(&upstream) {
        return playlist_response(upstream, &proxy_prefix).await;
    }
    relay_response(state, upstream, cancelled, peer.ip(), &id, &target_url, user_agent)
}

async fn proxy_target_url(
    state: Arc<AppState>,
    target_url: &str,
    proxy_prefix: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Response {
    if !target_url.contains(".m3u8") {
        return pipe_or_playlist(&state, target_url, proxy_prefix, user_agent, headers).await;
    }
    let is_tv = proxy_prefix != "/proxy";
    let fetched = if is_tv {
        fetch_playlist_patiently(&state, target_url, user_agent).await
    } else {
        fetch_playlist(&state.http_client, target_url, user_agent, 3).await
    };
    let Ok((final_url, playlist)) = fetched else {
        return (StatusCode::BAD_GATEWAY, "Upstream playlist unavailable").into_response();
    };

    // The phone's player picks quality, audio and subtitles by itself, so it gets the whole master.
    // For the TV a single compatible variant is chosen, unless audio comes as separate tracks.
    let choose_for_tv = is_tv
        && playlist.contains("#EXT-X-STREAM-INF:")
        && !playlist.contains("TYPE=AUDIO");
    if choose_for_tv {
        let variants = parse_hls_master_variants(&playlist, &final_url);
        let tv = state.tv_capabilities.read().expect("tv lock").clone();
        let pref = *state.preferred_height.read().expect("pref lock");
        if let Some(chosen) = select_best_variant(&variants, &tv, pref) {
            if let Ok((sub_final_url, sub_playlist)) =
                fetch_playlist(&state.http_client, &chosen.url, user_agent, 3).await
            {
                return serve_hls_playlist(&sub_playlist, &sub_final_url, proxy_prefix);
            }
        }
    }
    serve_hls_playlist(&playlist, &final_url, proxy_prefix)
}

/// The playlist version of [`open_patiently`].
async fn fetch_playlist_patiently(
    state: &AppState,
    url: &str,
    user_agent: Option<&str>,
) -> Result<(String, String), String> {
    for wait in OPEN_RETRIES {
        let fetched = fetch_playlist(&state.http_client, url, user_agent, 1).await;
        if !fetched.as_ref().is_err_and(|e| !e.starts_with("HTTP 404")) {
            return fetched;
        }
        tokio::time::sleep(wait).await;
    }
    fetch_playlist(&state.http_client, url, user_agent, 1).await
}

/// Seeks go straight to where the file was found last time, falling back to its own address.
async fn open_remembering(
    state: &AppState,
    target_url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Option<reqwest::Response> {
    let seeks = headers.contains_key(header::RANGE);
    if let Some(known) = state.relays.known_address(target_url).filter(|_| seeks) {
        let response = open_upstream(state, &known, user_agent, headers).await;
        if let Some(response) = response.filter(|r| r.status() == StatusCode::PARTIAL_CONTENT) {
            return Some(response);
        }
        state.relays.forget_address(target_url);
    }
    let response = open_upstream(state, target_url, user_agent, headers).await?;
    if response.status() == StatusCode::PARTIAL_CONTENT && response.url().as_str() != target_url {
        state.relays.remember_address(target_url, response.url().as_str());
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

/// Passes a video through without buffering it (Range-aware, so VOD can seek).
pub async fn pipe(
    state: Arc<AppState>,
    tv: IpAddr,
    item: &TvItem,
    whole_file: bool,
    headers: &HeaderMap,
) -> Response {
    if whole_file {
        if let Some(response) = relay::resume(&state, tv, &item.id, headers).await {
            return response;
        }
    }
    let agent = item.user_agent.as_deref();
    match open_relay(&state, tv, &item.id, whole_file, &item.url, agent, headers).await {
        Ok((upstream, cancelled)) => {
            relay_response(state, upstream, cancelled, tv, &item.id, &item.url, agent)
        }
        Err(status) => status.into_response(),
    }
}

/// Opens a video for `tv`, giving up when the TV asks for something else meanwhile.
async fn open_relay(
    state: &AppState,
    tv: IpAddr,
    id: &str,
    whole_file: bool,
    url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Result<(reqwest::Response, oneshot::Receiver<()>), StatusCode> {
    let mut cancelled = state.relays.begin(tv, id, whole_file);
    // A player that reads two parts of a file at once must do with one if the account allows no more.
    let make_room = || {
        if whole_file {
            state.relays.keep_latest(tv);
        }
    };
    let upstream = tokio::select! {
        _ = &mut cancelled => return Err(StatusCode::CONFLICT),
        upstream = open_patiently(state, url, user_agent, headers, make_room) => upstream,
    };
    let is_delivering = upstream
        .as_ref()
        .is_some_and(|u| u.status().is_success() || u.status() == StatusCode::RANGE_NOT_SATISFIABLE);
    if whole_file {
        state.relays.note(id, is_delivering);
    }
    match upstream {
        // The provider's error page is not a video.
        Some(upstream) if !is_delivering => Err(upstream.status()),
        Some(upstream) => Ok((upstream, cancelled)),
        None => Err(StatusCode::BAD_GATEWAY),
    }
}

fn relay_response(
    state: Arc<AppState>,
    upstream: reqwest::Response,
    cancelled: oneshot::Receiver<()>,
    tv: IpAddr,
    id: &str,
    url: &str,
    user_agent: Option<&str>,
) -> Response {
    let source = Source {
        tv,
        item: id.to_string(),
        url: url.to_string(),
        user_agent: user_agent.map(str::to_string),
    };
    response_head(&upstream)
        .body(relay::body(state, upstream, cancelled, source))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

/// Providers refuse for a moment while the previous video still counts as open.
pub(crate) async fn open_patiently(
    state: &AppState,
    url: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
    on_refusal: impl Fn(),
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
        on_refusal();
        tokio::time::sleep(wait).await;
    }
    open_remembering(state, url, user_agent, headers).await
}

/// Some servers answer an address without `.m3u8` with a playlist; it needs rewriting too.
async fn pipe_or_playlist(
    state: &AppState,
    target_url: &str,
    proxy_prefix: &str,
    user_agent: Option<&str>,
    headers: &HeaderMap,
) -> Response {
    match open_delivering(state, target_url, user_agent, headers).await {
        Some((upstream, None)) if is_playlist(&upstream) => {
            playlist_response(upstream, proxy_prefix).await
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
        let mut upstream = open_patiently(state, url, user_agent, headers, || {}).await?;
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

async fn playlist_response(upstream: reqwest::Response, proxy_prefix: &str) -> Response {
    let final_url = upstream.url().to_string();
    match upstream.text().await {
        Ok(playlist) => serve_hls_playlist(&playlist, &final_url, proxy_prefix),
        Err(_) => (StatusCode::BAD_GATEWAY, "Upstream playlist unavailable").into_response(),
    }
}

fn response_head(upstream: &reqwest::Response) -> axum::http::response::Builder {
    let status = StatusCode::from_u16(upstream.status().as_u16()).unwrap_or(StatusCode::OK);
    let mut builder = Response::builder()
        .status(status)
        .header(header::ACCESS_CONTROL_ALLOW_ORIGIN, "*");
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

fn pipe_response(upstream: reqwest::Response, first: Option<bytes::Bytes>) -> Response {
    let builder = response_head(&upstream);
    let byte_stream = futures_util::stream::iter(first.map(Ok))
        .chain(upstream.bytes_stream())
        .map(|chunk| chunk.map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e)));
    builder
        .body(Body::from_stream(byte_stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

/// Joins the segments of an HLS stream into one continuous MPEG-TS, for TVs whose DLNA player does
/// not understand playlists. Stops as soon as the TV closes the connection.
pub async fn hls_as_ts(state: Arc<AppState>, url: String, user_agent: Option<String>) -> Response {
    let (tx, rx) = tokio::sync::mpsc::channel::<Result<bytes::Bytes, std::io::Error>>(4);
    tokio::spawn(async move {
        let ua = user_agent.as_deref();
        let client = &state.http_client;
        let mut playlist_url = url;
        let mut sent: HashSet<String> = HashSet::new();
        let mut failures = 0;
        while failures < 5 && !tx.is_closed() {
            let Ok((final_url, playlist)) = fetch_playlist(client, &playlist_url, ua, 3).await else {
                failures += 1;
                tokio::time::sleep(Duration::from_secs(failures)).await;
                continue;
            };
            if playlist.contains("#EXT-X-STREAM-INF:") {
                let variants = parse_hls_master_variants(&playlist, &final_url);
                let tv = state.tv_capabilities.read().expect("tv lock").clone();
                match select_best_variant(&variants, &tv, None) {
                    Some(v) if v.url != playlist_url => playlist_url = v.url.clone(),
                    _ => return,
                }
                continue;
            }
            let ended = playlist.contains("#EXT-X-ENDLIST");
            let segments: Vec<String> = playlist
                .lines()
                .map(str::trim)
                .filter(|l| !l.is_empty() && !l.starts_with('#'))
                .map(|l| crate::parser::resolve_url(&final_url, l))
                .collect();
            // Start near the live edge, but keep every segment of a finished one.
            let skip = if sent.is_empty() && !ended { segments.len().saturating_sub(3) } else { 0 };
            for segment in segments.iter().skip(skip) {
                if !sent.insert(segment.clone()) {
                    continue;
                }
                if send_segment(&state, segment, ua, &tx).await {
                    failures = 0;
                }
                if tx.is_closed() {
                    return;
                }
            }
            if ended {
                return;
            }
            if sent.len() > 500 {
                sent.retain(|s| segments.contains(s));
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    });
    let body = futures_util::stream::unfold(rx, |mut rx| async move {
        rx.recv().await.map(|chunk| (chunk, rx))
    });
    Response::new(Body::from_stream(body))
}

/// Sends one segment, asking again when the provider refuses or drops it halfway: a missing piece is
/// a jump in the picture. What was already sent is skipped, never repeated.
async fn send_segment(
    state: &AppState,
    segment: &str,
    user_agent: Option<&str>,
    tx: &tokio::sync::mpsc::Sender<Result<bytes::Bytes, std::io::Error>>,
) -> bool {
    let mut sent = 0;
    for attempt in 0..3u64 {
        if attempt > 0 {
            tokio::time::sleep(Duration::from_millis(300 * attempt)).await;
        }
        let mut request = state.http_client.get(segment);
        if let Some(ua) = user_agent {
            request = request.header(header::USER_AGENT, ua);
        }
        let Ok(response) = request.send().await else { continue };
        if !response.status().is_success() {
            continue;
        }
        let mut skip = sent;
        let mut body = response.bytes_stream();
        loop {
            let mut chunk = match body.next().await {
                Some(Ok(chunk)) => chunk,
                Some(Err(_)) => break,
                None => return true,
            };
            let repeated = skip.min(chunk.len());
            let chunk = chunk.split_off(repeated);
            skip -= repeated;
            if chunk.is_empty() {
                continue;
            }
            state.access.touch();
            sent += chunk.len();
            if tx.send(Ok(chunk)).await.is_err() {
                return false;
            }
        }
    }
    false
}

fn serve_hls_playlist(playlist: &str, base_url: &str, proxy_prefix: &str) -> Response {
    let rewritten = rewrite_hls_playlist(playlist, base_url, proxy_prefix);
    cors_ok_response("application/vnd.apple.mpegurl", Body::from(rewritten))
}

fn cors_ok_response(content_type: &str, body: Body) -> Response {
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::ACCESS_CONTROL_ALLOW_ORIGIN, "*")
        .body(body)
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

fn find_stream_url(state: &AppState, id: &str) -> Option<String> {
    let cat = state.catalog.read().expect("catalog lock");
    if let Some(ch) = cat.channels.iter().find(|c| c.id == id) {
        return Some(ch.stream_url.clone());
    }
    if let Some(vod) = cat.movies.iter().find(|m| m.id == id) {
        return Some(vod.stream_url.clone());
    }
    for series in &cat.series {
        if let Some(ep) = series.episodes.iter().find(|e| e.id == id) {
            return Some(ep.stream_url.clone());
        }
    }
    None
}

async fn ws_handler(ws: WebSocketUpgrade, State(state): State<Arc<AppState>>) -> Response {
    ws.on_upgrade(move |socket| handle_socket(socket, state))
}

async fn handle_socket(mut socket: WebSocket, state: Arc<AppState>) {
    let mut rx = state.sync_tx.subscribe();
    let period = Duration::from_secs(30);
    let mut ping = tokio::time::interval_at(tokio::time::Instant::now() + period, period);
    loop {
        let message = tokio::select! {
            event = rx.recv() => match event {
                Ok(event) => match serde_json::to_string(&event) {
                    Ok(json) => Message::Text(json),
                    Err(_) => continue,
                },
                // A slow TV only misses old events; it must not lose the connection.
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => break,
            },
            incoming = socket.recv() => match incoming {
                Some(Ok(_)) => {
                    state.access.touch();
                    continue;
                }
                _ => break,
            },
            _ = ping.tick() => Message::Ping(Vec::new()),
        };
        if socket.send(message).await.is_err() {
            break;
        }
    }
}
