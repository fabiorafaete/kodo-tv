//! The phone's own player asking for video through the local server.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

use axum::http::{header, HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::get;
use axum::Router;
use smart_iptv_core::proxy::{start_server, AppState};

/// Puts `provider` on the network and returns the address the player asks for `path` at.
async fn through_the_phone(provider: Router, path: &str) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let source = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, provider).await.unwrap() });
    let (address, _) = start_server("127.0.0.1:0", Arc::new(AppState::default())).await.unwrap();
    format!("http://{address}/proxy?target=http://{source}{path}")
}

#[tokio::test]
async fn playlists_keep_user_agent_keys_and_quality_choices() {
    let provider = Router::new()
        .route("/live/1.m3u8", get(|headers: HeaderMap| async move {
            // Servers that only accept the playlist's own player.
            if headers.get(header::USER_AGENT).and_then(|v| v.to_str().ok()) != Some("MyPlayer") {
                return StatusCode::FORBIDDEN.into_response();
            }
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin\"\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST\n".into_response()
        }));
    let address = through_the_phone(provider, "/live/1.m3u8").await;
    let client = reqwest::Client::new();
    assert_eq!(client.get(&address).send().await.unwrap().status(), 502);
    let text = client.get(&address).header(header::USER_AGENT, "MyPlayer").send().await.unwrap().text().await.unwrap();
    assert!(text.contains("URI=\"/proxy?target="), "{text}");

    let master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1920x1080\nhigh.m3u8\n";
    let address = through_the_phone(Router::new().route("/master.m3u8", get(move || async move { master })), "/master.m3u8").await;
    let text = reqwest::get(address).await.unwrap().text().await.unwrap();
    assert!(text.contains("low.m3u8") && text.contains("high.m3u8"), "{text}");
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
    let address = through_the_phone(app, "/movie/1.mp4").await;
    let started = std::time::Instant::now();
    let video = reqwest::get(address).await.unwrap();
    assert_eq!(video.text().await.unwrap(), "video");
    assert_eq!(asked.load(Ordering::SeqCst), 2);
    assert!(started.elapsed() < Duration::from_secs(12));
}

async fn phone_asks(provider: Router) -> reqwest::Response {
    reqwest::get(through_the_phone(provider, "/live/1.ts").await).await.unwrap()
}

#[tokio::test]
async fn the_phone_asks_again_when_the_account_is_still_busy() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let video = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        match count.fetch_add(1, Ordering::SeqCst) {
            0 => StatusCode::FORBIDDEN.into_response(),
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
