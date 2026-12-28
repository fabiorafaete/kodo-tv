use std::sync::Arc;

use axum::http::{header, HeaderMap, StatusCode};
use axum::response::Response;
use axum::routing::get;
use axum::Router;
use futures_util::StreamExt;
use tokio_tungstenite::connect_async;

use smart_iptv_core::continue_watching::ContinueWatchingStore;
use smart_iptv_core::models::{
    Channel, ContentKind, ContinueWatchingEntry, Episode, ParsedCatalog, SeriesItem,
    StreamVariant, TvCapabilities, VodItem,
};
use smart_iptv_core::parser::{
    fetch_and_parse_xtream, parse_hls_master_variants, parse_m3u, parse_xtream_categories,
    parse_xtream_live, parse_xtream_vod,
};
use smart_iptv_core::proxy::{start_server, AppState};
use smart_iptv_core::quality::select_best_variant;

#[test]
fn parses_m3u_with_logos_categories_and_numbers() {
    let sample = r#"#EXTM3U
#EXTINF:-1 tvg-chno="44" tvg-logo="https://img.example/44.png" group-title="Notícias",Canal 44 News
https://stream.example/44.m3u8
#EXTINF:-1 tvg-logo="https://img.example/esporte.png" group-title="Esportes",Esporte HD
https://stream.example/esporte.m3u8
"#;
    let cat = parse_m3u(sample);
    assert_eq!(cat.categories.len(), 2);
    assert_eq!(cat.channels.len(), 2);
    assert_eq!(cat.channels[0].number, 44);
    assert_eq!(cat.channels[0].name, "Canal 44 News");
    assert_eq!(
        cat.channels[0].logo_url.as_deref(),
        Some("https://img.example/44.png")
    );
    assert_eq!(cat.channels[1].number, 45);
}

#[test]
fn parses_xtream_live_vod_and_handles_invalid_json() {
    let cats_json = r#"[{"category_id":"10","category_name":"Filmes Ação"}]"#;
    let cats = parse_xtream_categories(cats_json, ContentKind::Movie).unwrap();
    assert_eq!(cats[0].name, "Filmes Ação");

    let live_json = r#"[{"num":12,"name":"TV Cultura","stream_id":99,"stream_icon":"https://img/c.png","category_id":"10"}]"#;
    let live = parse_xtream_live(live_json, "http://iptv.local", "user", "pass", &cats).unwrap();
    assert_eq!(live[0].number, 12);
    assert_eq!(
        live[0].stream_url,
        "http://iptv.local/live/user/pass/99.m3u8"
    );

    let vod_json = r#"[{"name":"Filme Teste","stream_id":500,"stream_icon":"https://img/m.jpg","category_id":"10","container_extension":"mkv"}]"#;
    let vod = parse_xtream_vod(vod_json, "http://iptv.local", "user", "pass", &cats).unwrap();
    assert_eq!(
        vod[0].stream_url,
        "http://iptv.local/movie/user/pass/500.mkv"
    );

    assert!(parse_xtream_live("not-json", "http://x", "u", "p", &[]).is_err());
}

#[test]
fn selects_quality_according_to_tv_capabilities() {
    let variants = vec![
        StreamVariant {
            bandwidth: 12_000_000,
            width: 3840,
            height: 2160,
            codecs: Some("hvc1.1.6.L150,mp4a.40.2".to_string()),
            url: "http://example/4k.m3u8".to_string(),
            label: "2160p".to_string(),
        },
        StreamVariant {
            bandwidth: 5_000_000,
            width: 1920,
            height: 1080,
            codecs: Some("avc1.640028,mp4a.40.2".to_string()),
            url: "http://example/1080p.m3u8".to_string(),
            label: "1080p".to_string(),
        },
        StreamVariant {
            bandwidth: 2_500_000,
            width: 1280,
            height: 720,
            codecs: Some("avc1.4d401f,mp4a.40.2".to_string()),
            url: "http://example/720p.m3u8".to_string(),
            label: "720p".to_string(),
        },
    ];

    let tv_1080p = TvCapabilities {
        label: "Samsung 1080p".to_string(),
        max_width: 1920,
        max_height: 1080,
        supported_codecs: vec!["avc1".to_string()],
    };
    let best = select_best_variant(&variants, &tv_1080p, None).unwrap();
    assert_eq!(best.height, 1080);

    let forced_720 = select_best_variant(&variants, &tv_1080p, Some(720)).unwrap();
    assert_eq!(forced_720.height, 720);

    let tv_4k = TvCapabilities {
        label: "Samsung 4K".to_string(),
        max_width: 3840,
        max_height: 2160,
        supported_codecs: vec!["avc1".to_string(), "hvc1".to_string()],
    };
    let best_4k = select_best_variant(&variants, &tv_4k, None).unwrap();
    assert_eq!(best_4k.height, 2160);
}

#[test]
fn smart_continue_watching_queues_next_episode_and_ignores_accidental_opens() {
    let series = vec![SeriesItem {
        id: "ser_1".to_string(),
        name: "Série Exemplo".to_string(),
        category_id: "cat_ser".to_string(),
        category_name: "Séries".to_string(),
        cover_url: Some("https://img/ser.jpg".to_string()),
        episodes: vec![
            Episode {
                id: "ep_1".to_string(),
                series_id: "ser_1".to_string(),
                season: 1,
                episode_num: 1,
                title: "Piloto".to_string(),
                stream_url: "http://example/ep1.mp4".to_string(),
                duration_ms: 1_000_000,
            },
            Episode {
                id: "ep_2".to_string(),
                series_id: "ser_1".to_string(),
                season: 1,
                episode_num: 2,
                title: "Continuação".to_string(),
                stream_url: "http://example/ep2.mp4".to_string(),
                duration_ms: 1_000_000,
            },
        ],
    }];

    let mut store = ContinueWatchingStore::new();

    // Live TV channels must never enter Continue Watching
    store.update_progress(
        ContinueWatchingEntry {
            id: "ch_44".to_string(),
            kind: ContentKind::Live,
            title: "Canal 44".to_string(),
            subtitle: None,
            logo_url: None,
            stream_url: "http://example/44.m3u8".to_string(),
            position_ms: 120_000,
            duration_ms: 300_000,
            series_id: None,
            season: None,
            episode_num: None,
            updated_at_ms: 50,
        },
        &series,
    );
    assert!(store.list_sorted().is_empty());

    // Accidental 5s open on a long episode is ignored
    store.update_progress(
        ContinueWatchingEntry {
            id: "ep_1".to_string(),
            kind: ContentKind::SeriesEpisode,
            title: "Série Exemplo".to_string(),
            subtitle: Some("T1 E1".to_string()),
            logo_url: None,
            stream_url: "http://example/ep1.mp4".to_string(),
            position_ms: 5_000,
            duration_ms: 1_000_000,
            series_id: Some("ser_1".to_string()),
            season: Some(1),
            episode_num: Some(1),
            updated_at_ms: 100,
        },
        &series,
    );
    assert!(store.list_sorted().is_empty());

    // Watching 50% saves resume position
    store.update_progress(
        ContinueWatchingEntry {
            id: "ep_1".to_string(),
            kind: ContentKind::SeriesEpisode,
            title: "Série Exemplo".to_string(),
            subtitle: Some("T1 E1".to_string()),
            logo_url: None,
            stream_url: "http://example/ep1.mp4".to_string(),
            position_ms: 500_000,
            duration_ms: 1_000_000,
            series_id: Some("ser_1".to_string()),
            season: Some(1),
            episode_num: Some(1),
            updated_at_ms: 200,
        },
        &series,
    );
    assert_eq!(store.list_sorted().len(), 1);
    assert_eq!(store.list_sorted()[0].position_ms, 500_000);

    // Reaching 95% marks E1 complete and auto-queues E2 at 0ms
    store.update_progress(
        ContinueWatchingEntry {
            id: "ep_1".to_string(),
            kind: ContentKind::SeriesEpisode,
            title: "Série Exemplo".to_string(),
            subtitle: Some("T1 E1".to_string()),
            logo_url: None,
            stream_url: "http://example/ep1.mp4".to_string(),
            position_ms: 950_000,
            duration_ms: 1_000_000,
            series_id: Some("ser_1".to_string()),
            season: Some(1),
            episode_num: Some(1),
            updated_at_ms: 300,
        },
        &series,
    );
    let list = store.list_sorted();
    assert_eq!(list.len(), 1);
    assert_eq!(list[0].id, "ep_2");
    assert_eq!(list[0].position_ms, 0);
}

#[tokio::test]
async fn simulated_local_tv_end_to_end_zapping_quality_and_vod_seek() {
    // 1. Start mock upstream IPTV server (HLS master + variants + segments + Range VOD)
    let upstream_app = Router::new()
        .route(
            "/ch44/master.m3u8",
            get(|| async {
                (
                    [(header::CONTENT_TYPE, "application/vnd.apple.mpegurl")],
                    "#EXTM3U\n\
                     #EXT-X-STREAM-INF:BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS=\"hvc1\"\n\
                     4k.m3u8\n\
                     #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1\"\n\
                     1080p.m3u8\n",
                )
            }),
        )
        .route(
            "/ch44/1080p.m3u8",
            get(|| async {
                (
                    [(header::CONTENT_TYPE, "application/vnd.apple.mpegurl")],
                    "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n",
                )
            }),
        )
        .route(
            "/ch44/seg0.ts",
            get(|| async {
                (
                    [(header::CONTENT_TYPE, "video/mp2t")],
                    b"MOCK_TS_1080P_DATA".to_vec(),
                )
            }),
        )
        .route(
            "/vod/movie1.mp4",
            get(|headers: HeaderMap| async move {
                let payload = b"0123456789ABCDEFGHIJ";
                if let Some(range) = headers.get(header::RANGE).and_then(|v| v.to_str().ok()) {
                    if range == "bytes=10-19" {
                        return Response::builder()
                            .status(StatusCode::PARTIAL_CONTENT)
                            .header(header::CONTENT_RANGE, "bytes 10-19/20")
                            .body(axum::body::Body::from(&payload[10..20]))
                            .unwrap();
                    }
                }
                Response::builder()
                    .status(StatusCode::OK)
                    .body(axum::body::Body::from(&payload[..]))
                    .unwrap()
            }),
        );

    let upstream_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let upstream_addr = upstream_listener.local_addr().unwrap();
    let upstream_handle = tokio::spawn(async move {
        let _ = axum::serve(upstream_listener, upstream_app).await;
    });

    // 2. Build catalog and start Smart IPTV Rust local server
    let catalog = ParsedCatalog {
        categories: vec![],
        channels: vec![Channel {
            id: "ch_44".to_string(),
            number: 44,
            name: "Canal 44 HD".to_string(),
            category_id: "news".to_string(),
            category_name: "Notícias".to_string(),
            logo_url: Some("https://img.example/44.png".to_string()),
            stream_url: format!("http://{upstream_addr}/ch44/master.m3u8"),
            epg_now: None,
        }],
        movies: vec![VodItem {
            id: "mov_1".to_string(),
            name: "Filme Demo".to_string(),
            category_id: "acao".to_string(),
            category_name: "Ação".to_string(),
            cover_url: None,
            stream_url: format!("http://{upstream_addr}/vod/movie1.mp4"),
            container_ext: "mp4".to_string(),
            duration_ms: 120_000,
        }],
        series: vec![],
    };

    let state = Arc::new(AppState::new(catalog));
    let (server_addr, server_handle) = start_server("127.0.0.1:0", state.clone()).await.unwrap();
    let base = format!("http://{server_addr}");
    let client = reqwest::Client::new();

    // 3. Simulated TV loads HTML UI and checks universal TV remote support
    let html = client.get(format!("{base}/")).send().await.unwrap().text().await.unwrap();
    assert!(html.contains("Kodo<span>TV</span>"));
    assert!(html.contains("handleNumericKey"));
    assert!(html.contains("moveFocus"));
    assert!(html.contains("10009")); // Samsung Tizen Return key
    assert!(html.contains("461")); // LG webOS Back key
    assert!(html.contains("10252")); // Samsung MediaPlayPause key

    // 4. Simulated TV connects WebSocket and reports 1080p H.264 capabilities
    let (mut ws, _) = connect_async(format!("ws://{server_addr}/ws")).await.unwrap();
    let cap_status = client
        .post(format!("{base}/api/tv/capabilities"))
        .json(&TvCapabilities {
            label: "Simulated Samsung TV".to_string(),
            max_width: 1920,
            max_height: 1080,
            supported_codecs: vec!["avc1".to_string()],
        })
        .send()
        .await
        .unwrap()
        .status();
    assert_eq!(cap_status, StatusCode::OK);

    // 5. Simulated TV presses "44" -> receives WebSocket NowPlaying event
    let zap_resp = client
        .post(format!("{base}/api/zap/44"))
        .send()
        .await
        .unwrap();
    assert_eq!(zap_resp.status(), StatusCode::OK);
    let ws_msg = ws.next().await.unwrap().unwrap().into_text().unwrap();
    assert!(ws_msg.contains("\"number\":44"));
    assert!(ws_msg.contains("Canal 44 HD"));

    // 6. Simulated TV streams /stream/ch_44 -> Rust picks 1080p (not 4K!) & rewrites segment
    let playlist = client
        .get(format!("{base}/stream/ch_44"))
        .send()
        .await
        .unwrap()
        .text()
        .await
        .unwrap();
    assert!(playlist.contains("/stream/ch_44?target="));
    let seg_path = playlist
        .lines()
        .find(|l| l.starts_with("/stream/"))
        .expect("rewritten segment line");
    let seg_bytes = client
        .get(format!("{base}{seg_path}"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(&seg_bytes[..], b"MOCK_TS_1080P_DATA");

    // 7. Simulated TV seeks in VOD movie using HTTP Range
    let vod_resp = client
        .get(format!("{base}/stream/mov_1"))
        .header(header::RANGE, "bytes=10-19")
        .send()
        .await
        .unwrap();
    assert_eq!(vod_resp.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(&vod_resp.bytes().await.unwrap()[..], b"ABCDEFGHIJ");

    // 8. Simulated TV reports movie progress -> appears in /api/continue
    let cw_resp: Vec<ContinueWatchingEntry> = client
        .post(format!("{base}/api/progress"))
        .json(&ContinueWatchingEntry {
            id: "mov_1".to_string(),
            kind: ContentKind::Movie,
            title: "Filme Demo".to_string(),
            subtitle: None,
            logo_url: None,
            stream_url: format!("http://{upstream_addr}/vod/movie1.mp4"),
            position_ms: 45_000,
            duration_ms: 120_000,
            series_id: None,
            season: None,
            episode_num: None,
            updated_at_ms: 999,
        })
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(cw_resp.len(), 1);
    assert_eq!(cw_resp[0].id, "mov_1");

    // Verify parse_hls_master_variants directly as well
    let variants = parse_hls_master_variants(
        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\n1080p.m3u8\n",
        &format!("http://{upstream_addr}/ch44/master.m3u8"),
    );
    assert_eq!(variants[0].height, 1080);

    // 9. Verify /proxy?target=... works for direct Media3 playback
    let direct_proxy = client
        .get(format!(
            "{base}/proxy?target=http://{upstream_addr}/vod/movie1.mp4"
        ))
        .header(header::RANGE, "bytes=10-19")
        .send()
        .await
        .unwrap();
    assert_eq!(direct_proxy.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(&direct_proxy.bytes().await.unwrap()[..], b"ABCDEFGHIJ");

    // 10. Verify fetch_and_parse_xtream parallel sync against mock server
    let xtream_mock = Router::new().route(
        "/player_api.php",
        get(|axum::extract::Query(q): axum::extract::Query<std::collections::HashMap<String, String>>| async move {
            match q.get("action").map(String::as_str) {
                Some("get_live_categories") => "[{\"category_id\":\"1\",\"category_name\":\"Esportes\"}]",
                Some("get_vod_categories") => "[{\"category_id\":\"2\",\"category_name\":\"Filmes\"}]",
                Some("get_series_categories") => "[{\"category_id\":\"3\",\"category_name\":\"Séries\"}]",
                Some("get_live_streams") => "[{\"num\":1,\"name\":\"Sportv\",\"stream_id\":10,\"category_id\":\"1\"}]",
                Some("get_vod_streams") => "[{\"name\":\"Matrix\",\"stream_id\":20,\"category_id\":\"2\",\"container_extension\":\"mp4\"}]",
                Some("get_series") => "[{\"name\":\"Dark\",\"series_id\":30,\"category_id\":\"3\"}]",
                _ => "{}",
            }
        }),
    );
    let xt_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let xt_addr = xt_listener.local_addr().unwrap();
    let xt_handle = tokio::spawn(async move {
        let _ = axum::serve(xt_listener, xtream_mock).await;
    });
    let synced = fetch_and_parse_xtream(
        &smart_iptv_core::http_client::build_http_client(),
        &format!("http://{xt_addr}"),
        "u",
        "p",
    )
    .await
    .unwrap();
    assert_eq!(synced.channels.len(), 1);
    assert_eq!(synced.movies.len(), 1);
    assert_eq!(synced.series.len(), 1);
    xt_handle.abort();

    server_handle.abort();
    upstream_handle.abort();
}

#[tokio::test]
#[ignore = "Requires internet access to fetch free legal iptv-org playlist"]
async fn live_free_legal_iptv_org_playlist_and_simulated_tv() {
    let client = reqwest::Client::new();
    let m3u = client
        .get("https://iptv-org.github.io/iptv/countries/br.m3u")
        .send()
        .await
        .expect("fetch br.m3u")
        .text()
        .await
        .expect("read br.m3u");

    let catalog = parse_m3u(&m3u);
    assert!(!catalog.channels.is_empty(), "expected free legal BR channels");
    assert!(!catalog.categories.is_empty(), "expected categories");

    let first_num = catalog.channels[0].number;
    let state = Arc::new(AppState::new(catalog));
    let (addr, handle) = start_server("127.0.0.1:0", state).await.unwrap();

    let zapped = client
        .post(format!("http://{addr}/api/zap/{first_num}"))
        .send()
        .await
        .unwrap();
    assert_eq!(zapped.status(), StatusCode::OK);

    handle.abort();
}

#[tokio::test]
#[ignore = "Needs a real account in XTREAM_TEST_URL, XTREAM_TEST_USERNAME and XTREAM_TEST_PASSWORD"]
async fn live_xtream_and_m3u_both_work_on_simulated_tv() {
    let account = |name: &str| std::env::var(name).unwrap_or_else(|_| panic!("set {name}"));
    let server = account("XTREAM_TEST_URL");
    let username = account("XTREAM_TEST_USERNAME");
    let password = account("XTREAM_TEST_PASSWORD");
    let api = format!("{server}/player_api.php?username={username}&password={password}");
    let client = smart_iptv_core::http_client::build_http_client();

    // 1. Test Xtream API (categories + live streams)
    let cats_json = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{api}&action=get_live_categories"),
        3,
    )
    .await
    .expect("fetch xtream live categories");
    let cats = parse_xtream_categories(&cats_json, ContentKind::Live).unwrap();
    assert!(!cats.is_empty(), "expected Xtream live categories");

    let live_json = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{api}&action=get_live_streams"),
        3,
    )
    .await
    .expect("fetch xtream live streams");
    let xtream_channels =
        parse_xtream_live(&live_json, &server, &username, &password, &cats).unwrap();
    assert!(!xtream_channels.is_empty(), "expected Xtream live channels");
    assert!(xtream_channels.iter().any(|c| c.logo_url.is_some()));

    // 2. Test M3U URL via GET (same server)
    let m3u_text = smart_iptv_core::http_client::fetch_text_with_retry(
        &client,
        &format!("{server}/playlist/{username}/{password}/m3u_plus"),
        3,
    )
    .await
    .expect("fetch m3u_plus playlist");
    let m3u_catalog = parse_m3u(&m3u_text);
    assert!(!m3u_catalog.channels.is_empty(), "expected M3U channels");
    assert!(!m3u_catalog.categories.is_empty(), "expected M3U categories");

    // 3. Load into simulated TV server and test numeric zap on channel #1
    let first_num = xtream_channels[0].number;
    let state = Arc::new(AppState::new(ParsedCatalog {
        categories: cats,
        channels: xtream_channels,
        movies: vec![],
        series: vec![],
    }));
    let (addr, handle) = start_server("127.0.0.1:0", state).await.unwrap();
    let zapped = client
        .post(format!("http://{addr}/api/zap/{first_num}"))
        .send()
        .await
        .unwrap();
    assert_eq!(zapped.status(), StatusCode::OK);
    handle.abort();
}
