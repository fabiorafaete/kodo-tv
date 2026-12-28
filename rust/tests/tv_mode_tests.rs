//! TV mode as seen by another device on the Wi-Fi.

use std::net::{IpAddr, UdpSocket};
use std::sync::Arc;
use std::time::Duration;

use axum::http::{header, HeaderMap};
use axum::response::IntoResponse;
use axum::routing::get;
use axum::Router;
use smart_iptv_core::models::ParsedCatalog;
use smart_iptv_core::proxy::{start_server, AppState};
use smart_iptv_core::tv_library::TvLibrary;

/// Address of this machine on the network, so requests do not look like they come from the phone.
fn lan_ip() -> Option<IpAddr> {
    let socket = UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.0.2.1:9").ok()?;
    let ip = socket.local_addr().ok()?.ip();
    (!ip.is_loopback() && !ip.is_unspecified()).then_some(ip)
}

async fn upstream() -> String {
    let app = Router::new()
        .route("/live/u/p/1.m3u8", get(|headers: HeaderMap| async move {
            // Servers that only accept the playlist's own player.
            if headers.get(header::USER_AGENT).and_then(|v| v.to_str().ok()) != Some("MeuPlayer") {
                return axum::http::StatusCode::FORBIDDEN.into_response();
            }
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXT-X-ENDLIST\n".into_response()
        }))
        .route("/live/u/p/a.ts", get(|| async { "AAA" }))
        .route("/live/u/p/b.ts", get(|| async { "BBB" }))
        .route("/master.m3u8", get(|| async {
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1920x1080\nhigh.m3u8\n"
        }))
        .route("/player_api.php", get(|| async {
            r#"{"episodes":{"1":[{"id":"7","episode_num":1,"season":1,"title":"Piloto","container_extension":"mp4"}]}}"#
        }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    format!("http://{address}")
}

struct Setup {
    state: Arc<AppState>,
    lan: String,
    local: String,
    upstream: String,
}

async fn setup() -> Option<Setup> {
    let ip = lan_ip()?;
    let upstream = upstream().await;
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!(
        "I\tlive\tc1\t0\t0\tNotícias\tCanal & Um\t\t{upstream}/live/u/p/1.m3u8\tMeuPlayer\n\
         I\tseries\tc2\t0\t0\tDrama\tSérie\t\t{upstream}/series/u/p/30\t\n"
    );
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("0.0.0.0:0", state.clone()).await.unwrap();
    Some(Setup {
        state,
        lan: format!("http://{ip}:{}", address.port()),
        local: format!("http://127.0.0.1:{}", address.port()),
        upstream,
    })
}

#[tokio::test]
async fn other_devices_need_tv_mode_and_the_code() {
    let Some(s) = setup().await else { return };
    let tv = reqwest::Client::builder().redirect(reqwest::redirect::Policy::none()).build().unwrap();
    let status = |url: String, cookie: Option<String>| {
        let mut request = tv.get(url);
        if let Some(cookie) = cookie {
            request = request.header(header::COOKIE, cookie);
        }
        async move { request.send().await.unwrap().status().as_u16() }
    };
    let home = format!("{}/api/tv/home", s.lan);
    assert_eq!(status(home.clone(), None).await, 403, "closed by default");
    assert_eq!(status(format!("{}/api/tv/home", s.local), None).await, 200, "phone always works");

    s.state.set_tv_access("482913", "", None, 0);
    assert_eq!(status(home.clone(), None).await, 403);
    assert_eq!(status(format!("{}/proxy?target={}/a", s.lan, s.upstream), None).await, 403);
    assert_eq!(status(format!("{}/111111", s.lan), None).await, 403);
    let entry = tv.get(format!("{}/482913", s.lan)).send().await.unwrap();
    assert_eq!(entry.status(), 302);
    let cookie = entry.headers()[header::SET_COOKIE].to_str().unwrap();
    let cookie = Some(cookie.split(';').next().unwrap().to_string());
    assert_eq!(status(home.clone(), cookie.clone()).await, 200);
    assert_eq!(status(home.clone(), Some("kodo_tv=482914".into())).await, 403);

    for _ in 0..40 {
        status(format!("{}/000000", s.lan), None).await;
    }
    assert_eq!(status(format!("{}/482913", s.lan), None).await, 403, "guessing locks sign-in");
    assert_eq!(status(home.clone(), cookie.clone()).await, 200, "the open TV keeps working");
    s.state.set_tv_access("", "", None, 0);
    assert_eq!(status(home, cookie).await, 403, "closing cuts the TV off");
}

#[tokio::test]
async fn playlists_keep_user_agent_keys_and_quality_choices() {
    let Some(s) = setup().await else { return };
    let client = reqwest::Client::new();
    let text = client.get(format!("{}/stream/c1", s.local)).send().await.unwrap().text().await.unwrap();
    assert!(text.contains("URI=\"/stream/c1?target="), "{text}");
    let phone = client
        .get(format!("{}/proxy?target={}/live/u/p/1.m3u8", s.local, s.upstream))
        .header(header::USER_AGENT, "MeuPlayer");
    assert_eq!(phone.send().await.unwrap().status(), 200);
    let master = client.get(format!("{}/proxy?target={}/master.m3u8", s.local, s.upstream));
    let master = master.send().await.unwrap().text().await.unwrap();
    assert!(master.contains("low.m3u8") && master.contains("high.m3u8"), "{master}");
}

#[tokio::test]
async fn actions_on_the_tv_reach_the_app() {
    let Some(s) = setup().await else { return };
    let client = reqwest::Client::new();
    let base = &s.local;
    client.post(format!("{base}/api/tv/favorite/c1")).send().await.unwrap();
    let episodes = client.get(format!("{base}/api/tv/episodes/c2")).send().await.unwrap().text().await.unwrap();
    assert!(episodes.contains("Piloto") && !episodes.contains("/series/u/p"), "{episodes}");
    client
        .post(format!("{base}/api/tv/progress/c2e7"))
        .json(&serde_json::json!({"position_ms": 30000, "duration_ms": 100000}))
        .send()
        .await
        .unwrap();
    let state = s.state.clone();
    let events = tokio::task::spawn_blocking(move || {
        let wait = Duration::from_millis(200);
        (state.next_event(wait).unwrap(), state.next_event(wait).unwrap(), state.next_event(wait))
    })
    .await
    .unwrap();
    assert!(events.0.contains("\"favorite\"") && events.0.contains("true"));
    assert!(events.1.contains("30000") && events.1.contains("/series/u/p/7.mp4"));
    assert!(events.2.is_none());
}

#[tokio::test]
async fn dlna_browses_and_joins_segments() {
    let Some(s) = setup().await else { return };
    s.state.set_tv_access("482913", "tok", None, 0);
    let client = reqwest::Client::new();
    let browse = |id: &str| {
        let request = client
            .post(format!("{}/dlna/tok/control", s.lan))
            .header("SOAPACTION", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"")
            .body(format!("<s:Envelope><s:Body><u:Browse><ObjectID>{id}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><StartingIndex>0</StartingIndex><RequestedCount>0</RequestedCount></u:Browse></s:Body></s:Envelope>"));
        async move { request.send().await.unwrap().text().await.unwrap() }
    };
    assert!(browse("0").await.contains("Canais"));
    assert!(browse("live").await.contains("c:live:0"));
    let items = browse("c:live:0").await;
    assert!(items.contains("Canal &amp;amp; Um") && items.contains("/dlna/tok/s/c1"), "{items}");
    assert!(!items.contains("/live/u/p"), "stream address must stay on the phone");
    assert!(browse("s:c2").await.contains("Piloto"));
    assert!(browse("nada").await.contains("701"));
    let video = client.get(format!("{}/dlna/tok/s/c1", s.lan)).send().await.unwrap();
    assert_eq!(video.headers()[header::CONTENT_TYPE], "video/mpeg");
    assert_eq!(video.text().await.unwrap(), "AAABBB");
    let other = client.get(format!("{}/dlna/errado/device.xml", s.lan)).send().await.unwrap();
    assert_eq!(other.status(), 403);
    let api = client.get(format!("{}/api/tv/home", s.lan)).send().await.unwrap();
    assert_eq!(api.status(), 403, "the DLNA address does not open the rest");
}
