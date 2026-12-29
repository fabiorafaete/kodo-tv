//! TV mode as seen by another device on the Wi-Fi.

use std::net::{IpAddr, UdpSocket};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::http::{header, HeaderMap};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::Router;
use smart_iptv_core::models::ParsedCatalog;
use smart_iptv_core::proxy::{start_server, AppState};
use smart_iptv_core::tv_library::TvLibrary;
use smart_iptv_core::tv_player;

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
    assert_eq!(status(home.clone(), Some("kodo_tv=482914".into())).await, 403);
    let entry = tv.get(format!("{}/482913", s.lan)).send().await.unwrap();
    assert_eq!(entry.status(), 302);
    let cookie = entry.headers()[header::SET_COOKIE].to_str().unwrap();
    let cookie = Some(cookie.split(';').next().unwrap().to_string());
    assert_eq!(status(home.clone(), cookie.clone()).await, 200);

    s.state.set_tv_access("", "", None, 0);
    assert_eq!(status(home, cookie).await, 403, "closing cuts the TV off");

    s.state.set_tv_access("482913", "", None, 0);
    for _ in 0..40 {
        status(format!("{}/000000", s.lan), None).await;
    }
    assert_eq!(status(format!("{}/482913", s.lan), None).await, 403, "guessing locks sign-in");
}

#[tokio::test]
async fn a_browser_without_cookies_stays_in_after_opening_the_address() {
    let Some(s) = setup().await else { return };
    let client = reqwest::Client::new();
    let menu = format!("{}/api/tv/categories/live", s.lan);
    s.state.access.set("482913", "");
    assert_eq!(client.get(&menu).send().await.unwrap().status(), 403);
    assert!(client.get(format!("{}/482913", s.lan)).send().await.unwrap().status().is_success());
    assert!(client.get(&menu).send().await.unwrap().status().is_success());
    // A new code starts over.
    s.state.access.set("111111", "");
    assert_eq!(client.get(&menu).send().await.unwrap().status(), 403);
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

/// A provider that sends endless video and counts how many connections are being used.
async fn endless_provider() -> (String, Arc<AtomicUsize>) {
    struct InUse(Arc<AtomicUsize>);
    impl Drop for InUse {
        fn drop(&mut self) {
            self.0.fetch_sub(1, Ordering::SeqCst);
        }
    }
    let count = Arc::new(AtomicUsize::new(0));
    let counter = count.clone();
    let app = Router::new().route(
        "/movie/:id",
        get(move || {
            let counter = counter.clone();
            async move {
                counter.fetch_add(1, Ordering::SeqCst);
                let chunks = futures_util::stream::unfold(InUse(counter), |guard| async move {
                    let chunk = Ok::<_, std::io::Error>(bytes::Bytes::from(vec![0u8; 64 * 1024]));
                    Some((chunk, guard))
                });
                axum::body::Body::from_stream(chunks)
            }
        }),
    );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (format!("http://{address}"), count)
}

#[tokio::test]
async fn changing_video_frees_the_providers_connection() {
    let (provider, in_use) = endless_provider().await;
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!(
        "I\tmovie\tc1\t0\t0\tFilmes\tUm\t\t{provider}/movie/1.mp4\t\n\
         I\tmovie\tc2\t0\t0\tFilmes\tDois\t\t{provider}/movie/2.mp4\t\n"
    );
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let client = reqwest::Client::new();
    // Both answers are kept without being read, like a TV that went away without saying so.
    let first = client.get(format!("http://{address}/stream/c1")).send().await.unwrap();
    assert!(first.status().is_success());
    assert_eq!(in_use.load(Ordering::SeqCst), 1);
    let second = client.get(format!("http://{address}/stream/c2")).send().await.unwrap();
    assert!(second.status().is_success());
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert_eq!(in_use.load(Ordering::SeqCst), 1);
    drop((first, second));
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

/// A TV's own player: remembers what it was asked and reports `reported` as its state.
async fn tv_with_player(reported: &'static str) -> (reqwest::Url, Arc<Mutex<Vec<String>>>) {
    let calls = Arc::new(Mutex::new(Vec::new()));
    let log = calls.clone();
    let app = Router::new().route("/control", post(move |body: String| async move {
        log.lock().unwrap().push(body);
        format!("<r><CurrentTransportState>{reported}</CurrentTransportState></r>")
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (format!("http://{address}/control").parse().unwrap(), calls)
}

#[tokio::test]
async fn the_tvs_own_player_resumes_where_the_browser_stopped() {
    let (transport, calls) = tv_with_player("PLAYING").await;
    let client = reqwest::Client::new();
    let video = "http://phone/dlna/tok/s/c1";
    assert!(tv_player::start(&client, &transport, video, "<a>&</a>", 3_725_000).await);
    let calls = calls.lock().unwrap().join("\n");
    assert!(calls.contains("<CurrentURI>http://phone/dlna/tok/s/c1</CurrentURI>"), "{calls}");
    assert!(calls.contains("&lt;a&gt;&amp;&lt;/a&gt;"), "{calls}");
    assert!(calls.contains("<Target>01:02:05</Target>"), "{calls}");
}

#[tokio::test]
async fn a_video_the_tvs_player_refuses_is_reported() {
    let (transport, _) = tv_with_player("STOPPED").await;
    let client = reqwest::Client::new();
    assert!(!tv_player::start(&client, &transport, "http://phone/v", "", 0).await);
}

#[tokio::test]
async fn a_provider_that_is_busy_for_a_moment_is_asked_again() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let app = Router::new().route("/movie/1.mp4", get(move || async move {
        match count.fetch_add(1, Ordering::SeqCst) {
            0 => axum::http::StatusCode::FORBIDDEN.into_response(),
            _ => "video".into_response(),
        }
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!("I\tmovie\tc1\t0\t0\tFilmes\tUm\t\thttp://{provider}/movie/1.mp4\t\n");
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let video = reqwest::get(format!("http://{address}/stream/c1")).await.unwrap();
    assert_eq!(video.text().await.unwrap(), "video");
    assert_eq!(asked.load(Ordering::SeqCst), 2);
}

#[tokio::test]
async fn a_dropped_video_goes_on_from_the_same_byte() {
    let video: Arc<Vec<u8>> = Arc::new((0..300_000u32).map(|i| (i % 251) as u8).collect());
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    let file = video.clone();
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    tokio::spawn(async move {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        loop {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut request = vec![0; 4096];
            let size = socket.read(&mut request).await.unwrap();
            let request = String::from_utf8_lossy(&request[..size]).to_lowercase();
            let first = request
                .split("range: bytes=")
                .nth(1)
                .and_then(|r| r.split('-').next())
                .map_or(0, |n| n.parse::<usize>().unwrap());
            count.fetch_add(1, Ordering::SeqCst);
            let (last, total) = (file.len() - 1, file.len());
            let head = format!(
                "HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp4\r\nContent-Length: {}\r\nContent-Range: bytes {first}-{last}/{total}\r\nConnection: close\r\n\r\n",
                total - first
            );
            socket.write_all(head.as_bytes()).await.unwrap();
            // Drops the connection long before the promised end.
            let end = (first + 100_000).min(total);
            socket.write_all(&file[first..end]).await.unwrap();
            socket.shutdown().await.unwrap();
        }
    });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!("I\tmovie\tc1\t0\t0\tFilmes\tUm\t\thttp://{provider}/movie/1.mp4\t\n");
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let reply = reqwest::Client::new()
        .get(format!("http://{address}/stream/c1"))
        .header(header::RANGE, "bytes=0-")
        .send()
        .await
        .unwrap();
    assert!(reply.bytes().await.unwrap() == video.as_slice(), "every byte once and in order");
    assert_eq!(asked.load(Ordering::SeqCst), 3);
}

#[tokio::test]
async fn a_video_that_takes_long_to_start_is_not_asked_for_again() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let app = Router::new().route("/movie/1.mp4", get(move || async move {
        count.fetch_add(1, Ordering::SeqCst);
        // Answers at once, but the video itself comes later than a stall in the middle may take.
        let video = futures_util::stream::once(async {
            tokio::time::sleep(Duration::from_secs(10)).await;
            Ok::<_, std::io::Error>(bytes::Bytes::from_static(b"video"))
        });
        let headers = [(header::ACCEPT_RANGES, "bytes"), (header::CONTENT_LENGTH, "5")];
        (headers, axum::body::Body::from_stream(video))
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!("I\tmovie\tc1\t0\t0\tFilmes\tUm\t\thttp://{provider}/movie/1.mp4\t\n");
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state.clone()).await.unwrap();
    let video = reqwest::get(format!("http://{address}/stream/c1")).await.unwrap();
    assert_eq!(video.text().await.unwrap(), "video");
    assert_eq!(asked.load(Ordering::SeqCst), 1);
    assert!(state.relays.was_reached("c1"));
}

#[tokio::test]
async fn a_request_the_provider_lost_is_sent_again() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let app = Router::new().route("/movie/1.mp4", get(move || async move {
        if count.fetch_add(1, Ordering::SeqCst) == 0 {
            std::future::pending::<()>().await;
        }
        "video"
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let started = std::time::Instant::now();
    let video = reqwest::get(format!("http://{address}/proxy?target=http://{provider}/movie/1.mp4"))
        .await
        .unwrap();
    assert_eq!(video.text().await.unwrap(), "video");
    assert_eq!(asked.load(Ordering::SeqCst), 2);
    assert!(started.elapsed() < std::time::Duration::from_secs(12));
}

#[tokio::test]
async fn the_page_can_tell_a_provider_that_is_down() {
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let app = Router::new().route("/movie/2.mp4", get(|| async {
        (axum::http::StatusCode::SERVICE_UNAVAILABLE, "error page")
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    // Nothing listens on the port of the first one.
    let export = format!(
        "I\tmovie\tc1\t0\t0\tFilmes\tUm\t\thttp://127.0.0.1:1/movie/1.mp4\t\n\
         I\tmovie\tc2\t0\t0\tFilmes\tDois\t\thttp://{provider}/movie/2.mp4\t\n"
    );
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    for (id, status) in [("c1", 502), ("c2", 503)] {
        let video = reqwest::get(format!("http://{address}/stream/{id}")).await.unwrap();
        assert_eq!(video.status(), status);
        let reached = reqwest::get(format!("http://{address}/api/tv/reached/{id}")).await.unwrap();
        assert!(reached.text().await.unwrap().contains("false"));
    }
}

#[tokio::test]
async fn the_home_lists_every_category_and_items_come_in_pages() {
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let mut export = String::from("I\tmovie\tx\t0\t0\t\tSem categoria\t\thttp://s/x.mp4\t\n");
    for i in 0..500 {
        export += &format!("I\tmovie\tc{i}\t0\t0\tDrama\tFilme {i}\t\thttp://s/{i}.mp4\t\n");
    }
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let json = |path: &str| {
        let url = format!("http://{address}{path}");
        async move { reqwest::get(url).await.unwrap().json::<serde_json::Value>().await.unwrap() }
    };
    let home = json("/api/tv/home").await;
    assert_eq!(home["categories"]["movie"][1]["count"], 500);
    let page = json("/api/tv/items?kind=movie&cat=Drama&offset=480&limit=30").await;
    assert_eq!((page["total"].as_u64(), page["items"].as_array().unwrap().len()), (Some(500), 20));
    // An empty category is one of its own, not "everything".
    assert_eq!(json("/api/tv/items?kind=movie&cat=").await["total"], 1);
}

#[tokio::test]
async fn jumping_ahead_uses_what_the_phone_already_read() {
    let video: Arc<Vec<u8>> = Arc::new((0..9_000_000u32).map(|i| (i % 251) as u8).collect());
    let asked = Arc::new(AtomicUsize::new(0));
    let (count, file) = (asked.clone(), video.clone());
    let app = Router::new().route("/movie/1.mp4", get(move || async move {
        count.fetch_add(1, Ordering::SeqCst);
        ([(header::ACCEPT_RANGES, "bytes")], file.to_vec())
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let export = format!("I\tmovie\tc1\t0\t0\tFilmes\tUm\t\thttp://{provider}/movie/1.mp4\t\n");
    state.set_library(TvLibrary::from_reader(export.as_bytes()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    let client = reqwest::Client::new();
    let mut first = client.get(format!("http://{address}/stream/c1")).send().await.unwrap();
    first.chunk().await.unwrap();
    tokio::time::sleep(Duration::from_millis(500)).await;
    drop(first);
    // Ahead, and then back to a little before: both are still on the phone.
    for start in [7_000_000usize, 6_000_000] {
        let reply = client
            .get(format!("http://{address}/stream/c1"))
            .header(header::RANGE, format!("bytes={start}-"))
            .send()
            .await
            .unwrap();
        assert_eq!(reply.status(), 206);
        assert_eq!(reply.headers()[header::CONTENT_RANGE], format!("bytes {start}-8999999/9000000"));
        assert!(reply.bytes().await.unwrap() == video[start..], "the right bytes from {start}");
    }
    assert_eq!(asked.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn a_segment_that_fails_or_breaks_is_sent_whole() {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let provider = listener.local_addr().unwrap();
    tokio::spawn(async move {
        let mut asked = std::collections::HashMap::new();
        loop {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut request = vec![0; 4096];
            let size = socket.read(&mut request).await.unwrap();
            let request = String::from_utf8_lossy(&request[..size]).to_string();
            let path = request.split(' ').nth(1).unwrap().to_string();
            let times = asked.entry(path.clone()).or_insert(0);
            *times += 1;
            // The first piece is refused once; the second one breaks halfway once.
            let (status, body, length) = match (path.as_str(), *times) {
                ("/a.ts", 1) => ("503 Busy", "", 0),
                ("/a.ts", _) => ("200 OK", "AAAA", 4),
                ("/b.ts", 1) => ("200 OK", "BB", 4),
                ("/b.ts", _) => ("200 OK", "BBCC", 4),
                _ => ("200 OK", "#EXTM3U\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXT-X-ENDLIST\n", 0),
            };
            let length = if path.ends_with(".m3u8") { body.len() } else { length };
            let reply = format!("HTTP/1.1 {status}\r\nContent-Length: {length}\r\nConnection: close\r\n\r\n{body}");
            socket.write_all(reply.as_bytes()).await.unwrap();
            socket.shutdown().await.unwrap();
        }
    });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let reply = smart_iptv_core::proxy::hls_as_ts(state, format!("http://{provider}/1.m3u8"), None).await;
    let sent = axum::body::to_bytes(reply.into_body(), 1024).await.unwrap();
    assert_eq!(sent, "AAAABBCC");
}

/// The phone's own player asking for whatever `provider` answers.
async fn phone_asks(provider: Router) -> reqwest::Response {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let source = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, provider).await.unwrap() });
    let state = Arc::new(AppState::new(ParsedCatalog::default()));
    let (address, _) = start_server("127.0.0.1:0", state).await.unwrap();
    reqwest::get(format!("http://{address}/proxy?target=http://{source}/live/1.ts")).await.unwrap()
}

#[tokio::test]
async fn the_phone_asks_again_when_the_account_is_still_busy() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let video = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        match count.fetch_add(1, Ordering::SeqCst) {
            0 => axum::http::StatusCode::FORBIDDEN.into_response(),
            // Accepted, but with nothing in it.
            1 => axum::response::Html("").into_response(),
            _ => axum::body::Body::from_stream(futures_util::stream::iter(
                ["one", "two", "three"].map(Ok::<_, std::io::Error>),
            ))
            .into_response(),
        }
    })))
    .await;
    assert_eq!(video.status(), 200);
    assert_eq!(video.text().await.unwrap(), "onetwothree", "nothing lost or repeated");
    assert_eq!(asked.load(Ordering::SeqCst), 3);
}

#[tokio::test]
async fn an_empty_subtitle_is_left_alone() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let reply = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        count.fetch_add(1, Ordering::SeqCst);
        ([(header::CONTENT_TYPE, "text/vtt")], "")
    })))
    .await;
    assert_eq!(reply.status(), 200);
    assert_eq!(asked.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn a_provider_that_never_answers_is_given_up_in_time() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let started = std::time::Instant::now();
    let reply = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        count.fetch_add(1, Ordering::SeqCst);
        std::future::pending::<()>().await
    })))
    .await;
    assert_eq!(reply.status(), 502);
    assert!(started.elapsed() < Duration::from_secs(25));
    assert_eq!(asked.load(Ordering::SeqCst), 2, "once more in case the first was lost, then no more");
}
