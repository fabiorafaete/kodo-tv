use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::Arc;

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;
use once_cell::sync::OnceCell;
use tokio::runtime::Runtime;

use crate::cast::{self, Video};
use crate::parser::fetch_and_parse_xtream;
use crate::proxy::{start_server, AppState};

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
    APP_STATE.get_or_init(|| Arc::default())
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
    let bind = format!("127.0.0.1:{port}");
    match runtime().block_on(start_server(&bind, state)) {
        Ok((addr, _handle)) => {
            SERVER_PORT.store(addr.port(), Ordering::Relaxed);
            addr.port() as jint
        }
        Err(_) => match runtime().block_on(start_server("127.0.0.1:0", app_state().clone())) {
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

fn text(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value).map(String::from).unwrap_or_default()
}

fn answer(env: &JNIEnv, json: String) -> jstring {
    env.new_string(json).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// The TVs of the network, as `[{"name", "location"}]`. Takes up to a few seconds.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castFind<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    local_ip: JString<'local>,
) -> jstring {
    let me = text(&mut env, &local_ip).parse().ok();
    let found: Vec<_> = cast::find(me)
        .into_iter()
        .map(|(name, location)| serde_json::json!({ "name": name, "location": location }))
        .collect();
    answer(&env, serde_json::Value::from(found).to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castConnect<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    location: JString<'local>,
    local_ip: JString<'local>,
) -> jboolean {
    let me = text(&mut env, &local_ip).parse().ok();
    cast::connect(&text(&mut env, &location), me).into()
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castDisconnect<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    cast::disconnect();
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castLoad<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    video_json: JString<'local>,
    from_ms: jlong,
) {
    if let Ok(video) = serde_json::from_str::<Video>(&text(&mut env, &video_json)) {
        cast::load(video, from_ms, true);
    }
}

/// What follows the video known as `after`. An empty `video_json` means nothing does.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castSetNext<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    after: JString<'local>,
    video_json: JString<'local>,
) {
    let video = serde_json::from_str::<Video>(&text(&mut env, &video_json)).ok();
    cast::set_next(&text(&mut env, &after), video);
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castSetPlaying<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    on: jboolean,
) {
    cast::set_playing(on != 0);
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castSeek<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    to_ms: jlong,
) {
    cast::seek(to_ms);
}

#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castSetVolume<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    volume: jint,
) {
    cast::set_volume(volume);
}

/// How the TV is and what happened since the last call; empty without a connection.
#[no_mangle]
pub extern "system" fn Java_com_m3u_data_nativebridge_SmartIptvNative_castReport<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let report = cast::report().and_then(|r| serde_json::to_string(&r).ok()).unwrap_or_default();
    answer(&env, report)
}
