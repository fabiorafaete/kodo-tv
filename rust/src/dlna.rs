//! Minimal UPnP/DLNA media server. Lets TVs without a usable browser list the library in their own
//! "Sources" menu and be driven entirely by their own remote.

use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::Arc;
use std::time::Duration;

use axum::body::{Body, Bytes};
use axum::extract::{ConnectInfo, Path, State};
use axum::http::{header, HeaderMap, Method, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{any, get};
use axum::Router;
use tokio::net::UdpSocket;
use tokio::task::JoinHandle;

use crate::proxy::AppState;
use crate::tv_library::{Filter, Kind, TvItem};

const GROUP: Ipv4Addr = Ipv4Addr::new(239, 255, 255, 250);
const SSDP_PORT: u16 = 1900;
const DEVICE_TYPE: &str = "urn:schemas-upnp-org:device:MediaServer:1";
const CONTENT_DIRECTORY: &str = "urn:schemas-upnp-org:service:ContentDirectory:1";
const CONNECTION_MANAGER: &str = "urn:schemas-upnp-org:service:ConnectionManager:1";
const MAX_PAGE: usize = 200;

pub fn routes() -> Router<Arc<AppState>> {
    Router::new()
        .route("/dlna/:token/device.xml", get(device_description))
        .route("/dlna/:token/cds.xml", get(|| async { xml(CDS_SCPD.to_string()) }))
        .route("/dlna/:token/cms.xml", get(|| async { xml(CMS_SCPD.to_string()) }))
        .route("/dlna/:token/control", any(control))
        .route("/dlna/:token/event", any(event))
        .route("/dlna/:token/s/:id", get(stream))
}

// ---------------------------------------------------------------- discovery

pub fn spawn_discovery(ip: Ipv4Addr, port: u16, token: String) -> std::io::Result<JoinHandle<()>> {
    let socket = socket2::Socket::new(
        socket2::Domain::IPV4,
        socket2::Type::DGRAM,
        Some(socket2::Protocol::UDP),
    )?;
    socket.set_reuse_address(true)?;
    #[cfg(unix)]
    let _ = socket.set_reuse_port(true);
    socket.bind(&SocketAddr::from((Ipv4Addr::UNSPECIFIED, SSDP_PORT)).into())?;
    socket.join_multicast_v4(&GROUP, &ip)?;
    socket.set_multicast_if_v4(&ip)?;
    socket.set_multicast_ttl_v4(2)?;
    socket.set_nonblocking(true)?;
    let socket = UdpSocket::from_std(socket.into())?;
    let location = format!("http://{ip}:{port}/dlna/{token}/device.xml");
    let uuid = device_uuid(&token);
    Ok(tokio::spawn(async move {
        let group = SocketAddrV4::new(GROUP, SSDP_PORT);
        let mut announce = tokio::time::interval(Duration::from_secs(60));
        let mut buf = [0u8; 2048];
        loop {
            tokio::select! {
                _ = announce.tick() => {
                    for target in targets(&uuid) {
                        let message = notify(&target, &uuid, &location);
                        let _ = socket.send_to(message.as_bytes(), group).await;
                    }
                }
                received = socket.recv_from(&mut buf) => {
                    let Ok((len, peer)) = received else {
                        tokio::time::sleep(Duration::from_millis(500)).await;
                        continue;
                    };
                    let request = String::from_utf8_lossy(&buf[..len]);
                    let Some(wanted) = search_target(&request) else { continue };
                    for target in targets(&uuid) {
                        if wanted == "ssdp:all" || wanted == target {
                            let message = search_reply(&target, &uuid, &location);
                            let _ = socket.send_to(message.as_bytes(), peer).await;
                        }
                    }
                }
            }
        }
    }))
}

fn search_target(request: &str) -> Option<String> {
    if !request.starts_with("M-SEARCH") {
        return None;
    }
    request.lines().find_map(|line| {
        let (name, value) = line.split_once(':')?;
        name.trim()
            .eq_ignore_ascii_case("ST")
            .then(|| value.trim().to_string())
    })
}

fn device_uuid(token: &str) -> String {
    let hash = token
        .bytes()
        .fold(0xcbf29ce484222325u64, |h, b| (h ^ b as u64).wrapping_mul(0x100000001b3));
    format!("uuid:4b6f646f-5456-4000-8000-{:012x}", hash & 0xffff_ffff_ffff)
}

fn targets(uuid: &str) -> [String; 5] {
    [
        "upnp:rootdevice".into(),
        uuid.into(),
        DEVICE_TYPE.into(),
        CONTENT_DIRECTORY.into(),
        CONNECTION_MANAGER.into(),
    ]
}

fn usn(target: &str, uuid: &str) -> String {
    if target == uuid {
        uuid.to_string()
    } else {
        format!("{uuid}::{target}")
    }
}

fn notify(target: &str, uuid: &str, location: &str) -> String {
    format!(
        "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=180\r\n\
         LOCATION: {location}\r\nNT: {target}\r\nNTS: ssdp:alive\r\nSERVER: Android UPnP/1.0 KodoTV/1.0\r\n\
         USN: {}\r\n\r\n",
        usn(target, uuid)
    )
}

fn search_reply(target: &str, uuid: &str, location: &str) -> String {
    format!(
        "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=180\r\nEXT:\r\nLOCATION: {location}\r\n\
         SERVER: Android UPnP/1.0 KodoTV/1.0\r\nST: {target}\r\nUSN: {}\r\n\r\n",
        usn(target, uuid)
    )
}

// ---------------------------------------------------------------- description and control

async fn device_description(Path(token): Path<String>) -> Response {
    let uuid = device_uuid(&token);
    xml(format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\
<specVersion><major>1</major><minor>0</minor></specVersion><device>\
<deviceType>{DEVICE_TYPE}</deviceType><friendlyName>Kodo TV</friendlyName>\
<manufacturer>Kodo TV</manufacturer><modelName>Kodo TV</modelName><modelNumber>1</modelNumber>\
<UDN>{uuid}</UDN><dlna:X_DLNADOC>DMS-1.50</dlna:X_DLNADOC><serviceList>\
<service><serviceType>{CONTENT_DIRECTORY}</serviceType>\
<serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>\
<SCPDURL>/dlna/{token}/cds.xml</SCPDURL><controlURL>/dlna/{token}/control</controlURL>\
<eventSubURL>/dlna/{token}/event</eventSubURL></service>\
<service><serviceType>{CONNECTION_MANAGER}</serviceType>\
<serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>\
<SCPDURL>/dlna/{token}/cms.xml</SCPDURL><controlURL>/dlna/{token}/control</controlURL>\
<eventSubURL>/dlna/{token}/event</eventSubURL></service></serviceList></device></root>"
    ))
}

async fn event(Path(token): Path<String>) -> Response {
    // The library is static for a session, so subscriptions are accepted but never notified.
    let sid = device_uuid(&format!("{token}-event"));
    ([("SID", sid.as_str()), ("TIMEOUT", "Second-1800")], "").into_response()
}

async fn control(
    State(state): State<Arc<AppState>>,
    Path(token): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let action = headers
        .get("SOAPACTION")
        .and_then(|v| v.to_str().ok())
        .map(|v| v.trim_matches('"'))
        .and_then(|v| v.split_once('#'))
        .map(|(_, action)| action.to_string())
        .unwrap_or_default();
    let body = String::from_utf8_lossy(&body);
    match action.as_str() {
        "Browse" => {
            let host = headers
                .get(header::HOST)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default();
            let object = tag(&body, "ObjectID").unwrap_or_else(|| "0".into());
            let start = tag(&body, "StartingIndex").and_then(|v| v.parse().ok()).unwrap_or(0);
            let count = match tag(&body, "RequestedCount").and_then(|v| v.parse().ok()) {
                Some(0) | None => MAX_PAGE,
                Some(n) => MAX_PAGE.min(n),
            };
            let page = if tag(&body, "BrowseFlag").as_deref() == Some("BrowseMetadata") {
                metadata(&state, &object, &format!("http://{host}/dlna/{token}"))
            } else {
                children(&state, &object, start, count, &format!("http://{host}/dlna/{token}")).await
            };
            let Some(page) = page else {
                return soap_fault(701, "No such object");
            };
            let didl = didl(&page.entries.concat());
            soap(
                CONTENT_DIRECTORY,
                "Browse",
                &format!(
                    "<Result>{}</Result><NumberReturned>{}</NumberReturned>\
<TotalMatches>{}</TotalMatches><UpdateID>1</UpdateID>",
                    escape(&didl),
                    page.entries.len(),
                    page.total
                ),
            )
        }
        "GetSystemUpdateID" => soap(CONTENT_DIRECTORY, &action, "<Id>1</Id>"),
        "GetSearchCapabilities" => soap(CONTENT_DIRECTORY, &action, "<SearchCaps></SearchCaps>"),
        "GetSortCapabilities" => soap(CONTENT_DIRECTORY, &action, "<SortCaps></SortCaps>"),
        "GetProtocolInfo" => soap(
            CONNECTION_MANAGER,
            &action,
            "<Source>http-get:*:video/mpeg:*,http-get:*:video/mp4:*,http-get:*:video/x-matroska:*</Source><Sink></Sink>",
        ),
        "GetCurrentConnectionIDs" => {
            soap(CONNECTION_MANAGER, &action, "<ConnectionIDs>0</ConnectionIDs>")
        }
        _ => soap_fault(401, "Invalid Action"),
    }
}

struct Page {
    entries: Vec<String>,
    total: usize,
}

const ROOTS: [(&str, &str); 4] = [
    ("fav", "Favoritos"),
    ("live", "Canais"),
    ("movie", "Filmes"),
    ("series", "Séries"),
];

fn metadata(state: &AppState, object: &str, base: &str) -> Option<Page> {
    let library = state.library.read().expect("library lock");
    let entry = if let Some(id) = object.strip_prefix("i:") {
        item_entry(library.get(id)?, "0", base)
    } else {
        container(object, if object == "0" { "-1" } else { "0" }, "Kodo TV")
    };
    Some(Page {
        entries: vec![entry],
        total: 1,
    })
}

async fn children(
    state: &Arc<AppState>,
    object: &str,
    start: usize,
    count: usize,
    base: &str,
) -> Option<Page> {
    let slice = |entries: Vec<String>| Page {
        total: entries.len(),
        entries: entries.into_iter().skip(start).take(count).collect(),
    };
    if let Some(id) = object.strip_prefix("s:") {
        let episodes = state.episodes(id).await.ok()?;
        return Some(slice(
            episodes.iter().map(|e| item_entry(e, object, base)).collect(),
        ));
    }
    let library = state.library.read().expect("library lock");
    let list = |filter: &Filter| {
        let (total, items) = library.select(filter, start, count);
        Page {
            entries: items.iter().map(|i| item_entry(i, object, base)).collect(),
            total,
        }
    };
    if object == "0" {
        return Some(slice(
            ROOTS.iter().map(|(id, name)| container(id, "0", name)).collect(),
        ));
    }
    if object == "fav" {
        return Some(list(&Filter { favorites: true, ..Default::default() }));
    }
    if let Some(kind) = Kind::parse(object) {
        return Some(slice(
            library
                .categories(kind)
                .iter()
                .enumerate()
                .map(|(i, c)| container(&format!("c:{object}:{i}"), object, &c.name))
                .collect(),
        ));
    }
    let (kind, index) = object.strip_prefix("c:")?.split_once(':')?;
    let kind = Kind::parse(kind)?;
    let categories = library.categories(kind);
    let category = categories.get(index.parse::<usize>().ok()?)?;
    Some(list(&Filter {
        kind: Some(kind),
        category: Some(&category.name),
        ..Default::default()
    }))
}

pub(crate) fn didl(entries: &str) -> String {
    format!(
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" \
xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">{entries}</DIDL-Lite>"
    )
}

fn container(id: &str, parent: &str, name: &str) -> String {
    format!(
        "<container id=\"{}\" parentID=\"{}\" restricted=\"1\"><dc:title>{}</dc:title>\
<upnp:class>object.container.storageFolder</upnp:class></container>",
        escape(id),
        escape(parent),
        escape(name)
    )
}

pub(crate) fn item_entry(item: &TvItem, parent: &str, base: &str) -> String {
    if item.kind == Kind::Series {
        return container(&format!("s:{}", item.id), parent, &item.name);
    }
    let (mime, features) = media_type(item);
    let art = item
        .logo
        .as_deref()
        .map(|l| format!("<upnp:albumArtURI>{}</upnp:albumArtURI>", escape(l)))
        .unwrap_or_default();
    format!(
        "<item id=\"i:{id}\" parentID=\"{}\" restricted=\"1\"><dc:title>{}</dc:title>{art}\
<upnp:class>object.item.videoItem</upnp:class>\
<res protocolInfo=\"http-get:*:{mime}:{features}\">{base}/s/{id}</res></item>",
        escape(parent),
        escape(&item.name),
        id = escape(&item.id),
    )
}

fn media_type(item: &TvItem) -> (&'static str, &'static str) {
    const LIVE: &str = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    const FILE: &str = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    let path = item.url.split('?').next().unwrap_or_default().to_ascii_lowercase();
    if item.kind == Kind::Live || path.ends_with(".m3u8") || path.ends_with(".ts") {
        ("video/mpeg", LIVE)
    } else if path.ends_with(".mkv") {
        ("video/x-matroska", FILE)
    } else if path.ends_with(".avi") {
        ("video/x-msvideo", FILE)
    } else {
        ("video/mp4", FILE)
    }
}

async fn stream(
    State(state): State<Arc<AppState>>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Path((_, id)): Path<(String, String)>,
    method: Method,
    headers: HeaderMap,
) -> Response {
    let Some(item) = state.find_item(&id) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let (mime, features) = media_type(&item);
    let is_hls = item.url.contains(".m3u8");
    let mut response = if method == Method::HEAD && (is_hls || item.kind == Kind::Live) {
        StatusCode::OK.into_response()
    } else if is_hls {
        crate::proxy::hls_as_ts(state, item.url.clone(), item.user_agent.clone()).await
    } else {
        crate::proxy::pipe(state, peer.ip(), &item, method != Method::HEAD, &headers).await
    };
    let out = response.headers_mut();
    out.insert(header::CONTENT_TYPE, header::HeaderValue::from_static(mime));
    out.insert("contentFeatures.dlna.org", header::HeaderValue::from_static(features));
    out.insert("transferMode.dlna.org", header::HeaderValue::from_static("Streaming"));
    response
}

// ---------------------------------------------------------------- xml helpers

fn xml(body: String) -> Response {
    ([(header::CONTENT_TYPE, "text/xml; charset=\"utf-8\"")], Body::from(body)).into_response()
}

fn soap(service: &str, action: &str, content: &str) -> Response {
    xml(format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
<u:{action}Response xmlns:u=\"{service}\">{content}</u:{action}Response></s:Body></s:Envelope>"
    ))
}

fn soap_fault(code: u16, message: &str) -> Response {
    let body = xml(format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\
<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>\
<faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>\
<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>{code}</errorCode>\
<errorDescription>{message}</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
    ));
    (StatusCode::INTERNAL_SERVER_ERROR, body).into_response()
}

/// Enough XML for the flat SOAP arguments TVs send; ids are ours, so no entities are expected.
pub(crate) fn tag(body: &str, name: &str) -> Option<String> {
    let open = body.find(&format!("<{name}"))?;
    let start = open + body[open..].find('>')? + 1;
    let end = start + body[start..].find(&format!("</{name}>"))?;
    Some(body[start..end].trim().to_string())
}

pub(crate) fn escape(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for c in value.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            c if (c as u32) < 0x20 => {}
            c => out.push(c),
        }
    }
    out
}

const CDS_SCPD: &str = r#"<?xml version="1.0" encoding="utf-8"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList><action><name>Browse</name><argumentList><argument><name>ObjectID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument><argument><name>BrowseFlag</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument><argument><name>Filter</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument><argument><name>StartingIndex</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument><argument><name>RequestedCount</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument><argument><name>SortCriteria</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument><argument><name>Result</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument><argument><name>NumberReturned</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument><argument><name>TotalMatches</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument><argument><name>UpdateID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument></argumentList></action><action><name>GetSystemUpdateID</name><argumentList><argument><name>Id</name><direction>out</direction><relatedStateVariable>SystemUpdateID</relatedStateVariable></argument></argumentList></action><action><name>GetSearchCapabilities</name><argumentList><argument><name>SearchCaps</name><direction>out</direction><relatedStateVariable>SearchCapabilities</relatedStateVariable></argument></argumentList></action><action><name>GetSortCapabilities</name><argumentList><argument><name>SortCaps</name><direction>out</direction><relatedStateVariable>SortCapabilities</relatedStateVariable></argument></argumentList></action></actionList><serviceStateTable><stateVariable sendEvents="no"><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType><allowedValueList><allowedValue>BrowseMetadata</allowedValue><allowedValue>BrowseDirectChildren</allowedValue></allowedValueList></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>A_ARG_TYPE_UpdateID</name><dataType>ui4</dataType></stateVariable><stateVariable sendEvents="yes"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable><stateVariable sendEvents="no"><name>SearchCapabilities</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>SortCapabilities</name><dataType>string</dataType></stateVariable></serviceStateTable></scpd>"#;

const CMS_SCPD: &str = r#"<?xml version="1.0" encoding="utf-8"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList><action><name>GetProtocolInfo</name><argumentList><argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument><argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument></argumentList></action><action><name>GetCurrentConnectionIDs</name><argumentList><argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument></argumentList></action></actionList><serviceStateTable><stateVariable sendEvents="yes"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="yes"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable></serviceStateTable></scpd>"#;
