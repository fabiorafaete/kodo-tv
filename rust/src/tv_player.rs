//! Hands a video over to the TV's built-in player, which knows more formats than its browser.
//!
//! The browser's page asks for it once it cannot play something. The TV then reads the video
//! through the same DLNA address its "Sources" menu uses.

use std::collections::HashSet;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::extract::{ConnectInfo, Path, Query, State};
use axum::http::{header, HeaderMap, StatusCode};
use reqwest::Client;
use serde::Deserialize;
use tokio::net::UdpSocket;
use url::Url;

use crate::dlna::{self, escape, tag};
use crate::proxy::AppState;
use crate::tv_library::Kind;

const AV_TRANSPORT: &str = "urn:schemas-upnp-org:service:AVTransport:1";
const SEARCH_TIME: Duration = Duration::from_secs(4);
const REQUEST_TIME: Duration = Duration::from_secs(8);
const START_TIME: Duration = Duration::from_secs(30);
const POLL: Duration = Duration::from_secs(1);
/// Below this there is nothing worth resuming.
const MIN_RESUME_MS: u64 = 10_000;

#[derive(Deserialize)]
pub struct PlayQuery {
    #[serde(default)]
    position_ms: u64,
}

/// Answers once the TV is really playing, so the page knows whether to explain a failure.
pub async fn play(
    State(state): State<Arc<AppState>>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Path(id): Path<String>,
    Query(query): Query<PlayQuery>,
    headers: HeaderMap,
) -> StatusCode {
    let Some(item) = state.find_item(&id).filter(|i| i.kind != Kind::Series) else {
        return StatusCode::NOT_FOUND;
    };
    let host = headers.get(header::HOST).and_then(|h| h.to_str().ok());
    let (Some(host), Some(token)) = (host, state.access.dlna_token()) else {
        return StatusCode::CONFLICT;
    };
    let Some(transport) = find_transport(&state.http_client, peer.ip()).await else {
        return StatusCode::NOT_IMPLEMENTED;
    };
    let base = format!("http://{host}/dlna/{token}");
    let address = format!("{base}/s/{id}");
    let metadata = dlna::didl(&dlna::item_entry(&item, "0", &base));
    let position = if item.kind == Kind::Live { 0 } else { query.position_ms };
    match start(&state.http_client, &transport, &address, &metadata, position).await {
        true => StatusCode::NO_CONTENT,
        false => StatusCode::BAD_GATEWAY,
    }
}

/// Address that controls the player of the TV at `tv`. Only the TV that asked is considered.
async fn find_transport(client: &Client, tv: IpAddr) -> Option<Url> {
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)).await.ok()?;
    let search = format!(
        "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: {AV_TRANSPORT}\r\n\r\n"
    );
    let deadline = Instant::now() + SEARCH_TIME;
    let mut seen = HashSet::new();
    let mut buffer = [0u8; 2048];
    while Instant::now() < deadline {
        // Datagrams get lost on Wi-Fi, so the question is repeated until there is an answer.
        for target in [tv, IpAddr::V4(Ipv4Addr::new(239, 255, 255, 250))] {
            let _ = socket.send_to(search.as_bytes(), (target, 1900)).await;
        }
        let round = tokio::time::Instant::now() + Duration::from_millis(1300);
        while let Ok(Ok((size, from))) =
            tokio::time::timeout_at(round, socket.recv_from(&mut buffer)).await
        {
            let reply = String::from_utf8_lossy(&buffer[..size]);
            let Some(location) = location_of(&reply).filter(|_| from.ip() == tv) else { continue };
            if !seen.insert(location.clone()) {
                continue;
            }
            if let Some(transport) = transport_at(client, &location, tv).await {
                return Some(transport);
            }
        }
    }
    None
}

fn location_of(reply: &str) -> Option<String> {
    reply.lines().find_map(|line| {
        let (name, value) = line.split_once(':')?;
        name.trim().eq_ignore_ascii_case("location").then(|| value.trim().to_string())
    })
}

/// Reads the description at `location`, which must belong to `tv` like the address it names.
async fn transport_at(client: &Client, location: &str, tv: IpAddr) -> Option<Url> {
    let belongs = |url: &Url| url.host_str() == Some(tv.to_string().as_str());
    let location = Url::parse(location).ok().filter(belongs)?;
    let reply = client.get(location.clone()).timeout(REQUEST_TIME).send().await.ok()?;
    let description = reply.text().await.ok()?;
    let control = description
        .split("<service>")
        .skip(1)
        .find(|service| service.contains(":service:AVTransport:"))
        .and_then(|service| tag(service, "controlURL"))?;
    location.join(&control.replace("&amp;", "&")).ok().filter(belongs)
}

/// Plays `address` and waits until the TV confirms it. @return whether it is playing.
pub async fn start(
    client: &Client,
    transport: &Url,
    address: &str,
    metadata: &str,
    position_ms: u64,
) -> bool {
    // Some players refuse a new address while another one is loaded.
    let _ = call(client, transport, "Stop", "").await;
    let video = format!(
        "<CurrentURI>{}</CurrentURI><CurrentURIMetaData>{}</CurrentURIMetaData>",
        escape(address),
        escape(metadata)
    );
    if call(client, transport, "SetAVTransportURI", &video).await.is_none()
        || call(client, transport, "Play", "<Speed>1</Speed>").await.is_none()
    {
        return false;
    }
    if !confirmed(client, transport).await {
        let _ = call(client, transport, "Stop", "").await;
        return false;
    }
    if position_ms >= MIN_RESUME_MS {
        let seconds = position_ms / 1000;
        let target = format!(
            "<Unit>REL_TIME</Unit><Target>{:02}:{:02}:{:02}</Target>",
            seconds / 3600,
            seconds / 60 % 60,
            seconds % 60
        );
        let _ = call(client, transport, "Seek", &target).await;
    }
    true
}

/// A refused format may report "playing" for an instant, so two reports in a row are needed.
async fn confirmed(client: &Client, transport: &Url) -> bool {
    let deadline = Instant::now() + START_TIME;
    let (mut playing, mut stopped) = (0, 0);
    while Instant::now() < deadline {
        tokio::time::sleep(POLL).await;
        let state = call(client, transport, "GetTransportInfo", "")
            .await
            .and_then(|reply| tag(&reply, "CurrentTransportState"))
            .unwrap_or_default();
        match state.as_str() {
            "PLAYING" => (playing, stopped) = (playing + 1, 0),
            "STOPPED" | "NO_MEDIA_PRESENT" => (playing, stopped) = (0, stopped + 1),
            _ => (playing, stopped) = (0, 0),
        }
        if playing >= 2 {
            return true;
        }
        if stopped >= 5 {
            return false;
        }
    }
    false
}

async fn call(client: &Client, transport: &Url, action: &str, arguments: &str) -> Option<String> {
    let body = format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
<u:{action} xmlns:u=\"{AV_TRANSPORT}\"><InstanceID>0</InstanceID>{arguments}</u:{action}>\
</s:Body></s:Envelope>"
    );
    let reply = client
        .post(transport.clone())
        .header(header::CONTENT_TYPE, "text/xml; charset=\"utf-8\"")
        .header("SOAPACTION", format!("\"{AV_TRANSPORT}#{action}\""))
        .timeout(REQUEST_TIME)
        .body(body)
        .send()
        .await
        .ok()?;
    if !reply.status().is_success() {
        return None;
    }
    reply.text().await.ok()
}
