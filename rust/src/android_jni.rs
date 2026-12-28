use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::Arc;

use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use jni::JNIEnv;
use once_cell::sync::OnceCell;
use tokio::runtime::Runtime;

use crate::models::{ContinueWatchingEntry, ParsedCatalog, TvSyncEvent};
use crate::parser::{fetch_and_parse_xtream, parse_m3u};
use crate::proxy::{start_server, AppState};
use crate::tv_library::TvLibrary;

static RUNTIME: OnceCell<Runtime> = OnceCell::new();
static APP_STATE: OnceCell<Arc<AppState>> = OnceCell::new();
static SERVER_PORT: AtomicU16 = AtomicU16::new(0);

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("failed to init tokio runtime")
    })
}

fn app_state() -> &'static Arc<AppState> {
    APP_STATE.get_or_init(|| Arc::new(AppState::new(ParsedCatalog::default())))
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_parseM3uJson<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    raw_m3u: JString<'local>,
) -> jstring {
    let input: String = match env.get_string(&raw_m3u) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let catalog = parse_m3u(&input);
    let json = serde_json::to_string(&catalog).unwrap_or_else(|_| "{}".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_startLocalServer<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    preferred_port: jint,
) -> jint {
    let current = SERVER_PORT.load(Ordering::Relaxed);
    if current != 0 {
        return current as jint;
    }
    let port = u16::try_from(preferred_port).unwrap_or(8765);
    let state = app_state().clone();
    let bind = format!("0.0.0.0:{port}");
    match runtime().block_on(start_server(&bind, state)) {
        Ok((addr, _handle)) => {
            SERVER_PORT.store(addr.port(), Ordering::Relaxed);
            addr.port() as jint
        }
        Err(_) => match runtime().block_on(start_server("0.0.0.0:0", app_state().clone())) {
            Ok((addr, _handle)) => {
                SERVER_PORT.store(addr.port(), Ordering::Relaxed);
                addr.port() as jint
            }
            Err(_) => -1,
        },
    }
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_getProxyUrl<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    original_url: JString<'local>,
) -> jstring {
    let input: String = match env.get_string(&original_url) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let port = SERVER_PORT.load(Ordering::Relaxed);
    let out = if port == 0 || input.starts_with("http://127.0.0.1:") {
        input
    } else {
        let encoded = url::form_urlencoded::byte_serialize(input.as_bytes()).collect::<String>();
        format!("http://127.0.0.1:{port}/proxy?target={encoded}")
    };
    env.new_string(out)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_syncXtreamToFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    base_url: JString<'local>,
    username: JString<'local>,
    password: JString<'local>,
    output_path: JString<'local>,
) -> jstring {
    let Ok(base) = env.get_string(&base_url).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(user) = env.get_string(&username).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(pass) = env.get_string(&password).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(out_path) = env.get_string(&output_path).map(String::from) else {
        return std::ptr::null_mut();
    };

    let state = app_state().clone();
    let res = runtime().block_on(fetch_and_parse_xtream(&state.http_client, &base, &user, &pass));
    let summary = match res {
        Ok(catalog) => {
            let live = catalog.channels.len();
            let movies = catalog.movies.len();
            let series = catalog.series.len();
            let _ = write_tsv_catalog(&out_path, &catalog);
            serde_json::json!({ "ok": true, "live": live, "movies": movies, "series": series })
        }
        Err(err) => {
            serde_json::json!({ "ok": false, "error": err })
        }
    };

    env.new_string(summary.to_string())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn sanitize_tsv(s: &str) -> String {
    s.replace(['\t', '\n', '\r'], " ")
}

fn write_tsv_catalog(path: &str, catalog: &ParsedCatalog) -> std::io::Result<()> {
    use std::io::{BufWriter, Write};
    let file = std::fs::File::create(path)?;
    let mut w = BufWriter::new(file);
    for ch in &catalog.channels {
        let rel = ch.id.strip_prefix("xt_live_").unwrap_or(&ch.id);
        writeln!(
            w,
            "live\t{}\t{}\t{}\t{}\t{}",
            sanitize_tsv(&ch.category_name),
            sanitize_tsv(&ch.name),
            sanitize_tsv(ch.logo_url.as_deref().unwrap_or("")),
            sanitize_tsv(&ch.stream_url),
            sanitize_tsv(rel),
        )?;
    }
    for s in &catalog.series {
        let rel = s.id.strip_prefix("xt_series_").unwrap_or(&s.id);
        writeln!(
            w,
            "series\t{}\t{}\t{}\t\t{}",
            sanitize_tsv(&s.category_name),
            sanitize_tsv(&s.name),
            sanitize_tsv(s.cover_url.as_deref().unwrap_or("")),
            sanitize_tsv(rel),
        )?;
    }
    for m in &catalog.movies {
        let rel = m.id.strip_prefix("xt_vod_").unwrap_or(&m.id);
        writeln!(
            w,
            "vod\t{}\t{}\t{}\t{}\t{}",
            sanitize_tsv(&m.category_name),
            sanitize_tsv(&m.name),
            sanitize_tsv(m.cover_url.as_deref().unwrap_or("")),
            sanitize_tsv(&m.stream_url),
            sanitize_tsv(rel),
        )?;
    }
    w.flush()
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_syncXtreamDeltaToFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    base_url: JString<'local>,
    username: JString<'local>,
    password: JString<'local>,
    manifest_path: JString<'local>,
    output_path: JString<'local>,
) -> jstring {
    let Ok(base) = env.get_string(&base_url).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(user) = env.get_string(&username).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(pass) = env.get_string(&password).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(man_path) = env.get_string(&manifest_path).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(out_path) = env.get_string(&output_path).map(String::from) else {
        return std::ptr::null_mut();
    };

    let state = app_state().clone();
    let res = runtime().block_on(fetch_and_parse_xtream(&state.http_client, &base, &user, &pass));
    let summary = match res {
        Ok(catalog) => match crate::parser::write_catalog_delta_tsv(
            &catalog,
            &base,
            &user,
            &pass,
            &man_path,
            &out_path,
        ) {
            Ok(stats) => {
                serde_json::json!({
                    "ok": true,
                    "live": stats.live,
                    "movies": stats.movies,
                    "series": stats.series,
                    "upserts": stats.upserts,
                    "deletes": stats.deletes,
                    "unchanged": stats.unchanged,
                })
            }
            Err(err) => serde_json::json!({ "ok": false, "error": err }),
        },
        Err(err) => serde_json::json!({ "ok": false, "error": err }),
    };

    env.new_string(summary.to_string())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_updateContinueWatching<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    entry_json: JString<'local>,
) -> jstring {
    let Ok(raw) = env.get_string(&entry_json).map(String::from) else {
        return std::ptr::null_mut();
    };
    let Ok(entry) = serde_json::from_str::<ContinueWatchingEntry>(&raw) else {
        return std::ptr::null_mut();
    };
    let state = app_state();
    let series = state.catalog.read().expect("catalog lock").series.clone();
    let items = {
        let mut store = state.continue_store.write().expect("cw lock");
        store.update_progress(entry, &series);
        store.list_sorted()
    };
    let _ = state.sync_tx.send(TvSyncEvent::ContinueUpdated {
        items: items.clone(),
    });
    let json = serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Opens (non-empty `code`) or closes (empty `code`) the server to other devices on the Wi-Fi.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_setTvAccess<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    code: JString<'local>,
    dlna_token: JString<'local>,
    local_ip: JString<'local>,
) {
    let mut read = |value: &JString<'local>| -> String {
        env.get_string(value).map(String::from).unwrap_or_default()
    };
    let (code, token, ip) = (read(&code), read(&dlna_token), read(&local_ip));
    let port = SERVER_PORT.load(Ordering::Relaxed);
    let _guard = runtime().enter();
    app_state().set_tv_access(&code, &token, ip.parse().ok(), port);
}

/// Loads the library exported by the app. Returns the number of items, or -1 when unreadable.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_loadTvLibrary<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jint {
    let Ok(path) = env.get_string(&path).map(String::from) else {
        return -1;
    };
    if path.is_empty() {
        app_state().set_library(TvLibrary::default());
        return 0;
    }
    match std::fs::File::open(&path) {
        Ok(file) => {
            let library = TvLibrary::from_reader(std::io::BufReader::new(file));
            let count = library.len() as jint;
            app_state().set_library(library);
            count
        }
        Err(_) => -1,
    }
}

/// Blocks up to `timeout_ms` for something the person did on the TV (favourite, progress, played).
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_nextTvEvent<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    timeout_ms: jint,
) -> jstring {
    let timeout = std::time::Duration::from_millis(timeout_ms.max(0) as u64);
    app_state()
        .next_event(timeout)
        .and_then(|json| env.new_string(json).ok())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Seconds since a TV last talked to this phone.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_tvIdleSeconds<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    app_state().idle_seconds().min(i32::MAX as u64) as jint
}
