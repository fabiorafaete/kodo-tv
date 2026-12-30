//! The phone's own player asking for video through the local server.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;

use axum::extract::Path;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Redirect};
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

/// A minimal broadcast packet: a counter, and `n` to tell it apart.
fn packet(n: u8) -> Vec<u8> {
    let mut packet = vec![n; 188];
    packet[..4].copy_from_slice(&[0x47, 0x01, 0x00, 0x10 | n & 15]);
    packet
}

#[tokio::test]
async fn a_channel_that_drops_goes_on_in_the_same_answer() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let video = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        let turn = count.fetch_add(1, Ordering::SeqCst) as u8;
        let sent = (0..8).map(move |n| Ok(packet(turn * 8 + n)));
        let end = futures_util::stream::once(async {
            tokio::time::sleep(Duration::from_millis(200)).await;
            Err(std::io::Error::other("dropped"))
        });
        axum::body::Body::from_stream(futures_util::StreamExt::chain(futures_util::stream::iter(sent), end))
    })))
    .await;
    let all = video.bytes().await.unwrap();
    let seen: Vec<u8> = all.chunks(188).filter(|p| p[1] == 1).map(|p| p[187]).collect();
    assert!(seen.starts_with(&(0..16).collect::<Vec<_>>()), "{seen:?}");
    assert_eq!(asked.load(Ordering::SeqCst), 3, "given up once it only drops");
}

#[tokio::test]
async fn a_channel_off_the_air_ends_at_once() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let video = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        count.fetch_add(1, Ordering::SeqCst);
        let sent = (0..8).map(|n| Ok::<_, std::io::Error>(packet(n)));
        axum::body::Body::from_stream(futures_util::stream::iter(sent))
    })))
    .await;
    assert_eq!(video.bytes().await.unwrap().len(), 8 * 188);
    assert_eq!(asked.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn a_silent_channel_is_opened_again_while_the_player_is_kept_waiting() {
    let asked = Arc::new(AtomicUsize::new(0));
    let count = asked.clone();
    let video = phone_asks(Router::new().route("/live/1.ts", get(move || async move {
        let turn = count.fetch_add(1, Ordering::SeqCst) as u8;
        let sent = futures_util::stream::iter((0..8).map(move |n| Ok::<_, std::io::Error>(packet(turn * 8 + n))));
        axum::body::Body::from_stream(futures_util::StreamExt::chain(sent, futures_util::stream::pending()))
    })))
    .await;
    let mut parts = video.bytes_stream();
    let mut all = Vec::new();
    let reading = async {
        while !all.chunks(188).any(|p: &[u8]| p.len() == 188 && p[1] == 1 && p[187] == 15) {
            all.extend(futures_util::StreamExt::next(&mut parts).await.unwrap().unwrap());
        }
    };
    tokio::time::timeout(Duration::from_secs(22), reading).await.expect("opened again");
    assert_eq!(all.len() % 188, 0);
    assert!(all.chunks(188).any(|p| p[1..3] == [0x1F, 0xFF]), "told that the channel goes on");
}

/// A provider that sends the player through another server, whose addresses may expire. Returns where the
/// phone finds the film, how many times the provider was asked, and whether the last address still works.
async fn a_film_behind_a_redirect() -> (String, Arc<AtomicUsize>, Arc<AtomicUsize>) {
    let (asked, valid) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
    let (count, current) = (asked.clone(), valid.clone());
    let provider = Router::new()
        .route("/movie/1.mp4", get(move || async move {
            count.fetch_add(1, Ordering::SeqCst);
            Redirect::temporary(&format!("/file/{}", current.load(Ordering::SeqCst)))
        }))
        .route("/file/:token", get({
            let current = valid.clone();
            move |Path(token): Path<usize>, headers: HeaderMap| async move {
                if token != current.load(Ordering::SeqCst) {
                    return StatusCode::FORBIDDEN.into_response();
                }
                let (kind, ranges) = ((header::CONTENT_TYPE, "video/mp4"), (header::ACCEPT_RANGES, "bytes"));
                match headers.get(header::RANGE).and_then(|v| v.to_str().ok()) {
                    Some("bytes=4-") => {
                        (StatusCode::PARTIAL_CONTENT, [kind, ranges, (header::CONTENT_RANGE, "bytes 4-7/8")], "film").into_response()
                    }
                    _ => ([kind, ranges], "the film").into_response(),
                }
            }
        }));
    (through_the_phone(provider, "/movie/1.mp4").await, asked, valid)
}

async fn jump(address: &str) -> String {
    let answer = reqwest::Client::new().get(address).header(header::RANGE, "bytes=4-").send().await.unwrap();
    assert_eq!(answer.status(), 206);
    answer.text().await.unwrap()
}

#[tokio::test]
async fn jumps_in_a_film_go_straight_to_the_server_that_has_it() {
    let (address, asked, _) = a_film_behind_a_redirect().await;
    assert_eq!(reqwest::get(&address).await.unwrap().text().await.unwrap(), "the film");
    for _ in 0..3 {
        assert_eq!(jump(&address).await, "film");
    }
    assert_eq!(reqwest::get(&address).await.unwrap().text().await.unwrap(), "the film");
    assert_eq!(asked.load(Ordering::SeqCst), 1);
}

#[tokio::test]
async fn an_address_that_expired_is_asked_for_again() {
    let (address, asked, valid) = a_film_behind_a_redirect().await;
    assert_eq!(jump(&address).await, "film");
    valid.fetch_add(1, Ordering::SeqCst);
    assert_eq!(jump(&address).await, "film");
    assert_eq!(asked.load(Ordering::SeqCst), 2);
}
