//! DLNA (UPnP AV): what most TVs understand without installing anything.

use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, SocketAddr, UdpSocket};
use std::sync::mpsc;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use super::lan::{self, xml_all, xml_escape, xml_text, xml_unescape};

const AV: &str = "urn:schemas-upnp-org:service:AVTransport:1";
const CONNECTION: &str = "urn:schemas-upnp-org:service:ConnectionManager:1";
const RENDERING: &str = "urn:schemas-upnp-org:service:RenderingControl:1";
const PERMISSION: Duration = Duration::from_secs(25);
pub const LIVE_FEATURES: &str = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=8D100000000000000000000000000000";
pub const FEATURES: &str = "DLNA.ORG_OP=01;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000";

#[derive(Debug, Clone, PartialEq)]
pub struct TvDevice {
    pub name: String,
    pub location: String,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Doing {
    Playing,
    Paused,
    Loading,
    Stopped,
}

#[derive(Debug, Clone)]
pub struct TvStatus {
    pub doing: Doing,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub address: String,
}

#[derive(Debug)]
#[allow(dead_code)]
pub enum LinkError {
    Refused(String),
    Network(io::Error),
}

impl From<io::Error> for LinkError {
    fn from(e: io::Error) -> Self {
        LinkError::Network(e)
    }
}

pub struct Sheet<'a> {
    pub address: &'a str,
    pub title: &'a str,
    pub mime: &'a str,
    pub size: u64,
    pub duration_ms: i64,
    pub is_live: bool,
}

pub struct DlnaTv {
    transport: String,
    rendering: Option<String>,
    orders: Option<String>,
    connection: Option<String>,
    has_queue: OnceLock<bool>,
}

type Done = Result<(), LinkError>;

impl DlnaTv {
    pub fn open(location: &str) -> io::Result<Option<(TvDevice, DlnaTv)>> {
        let answer = lan::send("GET", location, &[], "", None)?;
        Ok(if answer.status == 200 { Self::read(location, &answer.body) } else { None })
    }

    pub fn read(location: &str, description: &str) -> Option<(TvDevice, DlnaTv)> {
        let base = url::Url::parse(location).ok()?;
        let services = xml_all(description, "service");
        let address = |kind: &str, tag: &str| {
            let service = services.iter().find(|s| xml_text(s, "serviceType").contains(&format!(":{kind}:")))?;
            let path = xml_unescape(xml_text(service, tag));
            if path.is_empty() { None } else { base.join(&path).ok().map(String::from) }
        };
        let transport = address("AVTransport", "controlURL")?;
        let name = xml_unescape(xml_text(description, "friendlyName"));
        let name = if name.trim().is_empty() { base.host_str().unwrap_or("TV").to_string() } else { name };
        let tv = DlnaTv {
            transport,
            rendering: address("RenderingControl", "controlURL"),
            orders: address("AVTransport", "SCPDURL"),
            connection: address("ConnectionManager", "controlURL"),
            has_queue: OnceLock::new(),
        };
        Some((TvDevice { name, location: location.into() }, tv))
    }

    pub fn load(&self, v: &Sheet) -> Done {
        let about = describe(v);
        self.ask(&self.transport, AV, "SetAVTransportURI", &[("CurrentURI", v.address), ("CurrentURIMetaData", &about)], Some(PERMISSION)).map(drop)
    }

    pub fn has_queue(&self) -> bool {
        *self.has_queue.get_or_init(|| {
            self.orders.as_ref().and_then(|o| lan::send("GET", o, &[], "", None).ok()).is_some_and(|a| a.body.contains("SetNextAVTransportURI"))
        })
    }

    pub fn load_next(&self, v: &Sheet) -> Done {
        if !self.has_queue() {
            return Err(LinkError::Refused("no queue".into()));
        }
        let about = describe(v);
        self.av("SetNextAVTransportURI", &[("NextURI", v.address), ("NextURIMetaData", &about)])
    }

    /// Goes to what is in the queue.
    pub fn next(&self) -> Done {
        self.av("Next", &[])
    }

    pub fn play(&self) -> Done {
        self.av("Play", &[("Speed", "1")])
    }

    pub fn pause(&self) -> Done {
        self.av("Pause", &[])
    }

    pub fn clear_next(&self) -> Done {
        self.av("SetNextAVTransportURI", &[("NextURI", ""), ("NextURIMetaData", "")])
    }

    pub fn stop(&self) -> Done {
        self.av("Stop", &[])
    }

    pub fn seek(&self, ms: i64) -> Done {
        self.av("Seek", &[("Unit", "REL_TIME"), ("Target", &lan::time_text(ms))])
    }

    pub fn status(&self) -> Result<TvStatus, LinkError> {
        let info = self.ask(&self.transport, AV, "GetTransportInfo", &[], None)?;
        let doing = match xml_text(&info, "CurrentTransportState") {
            "PLAYING" => Doing::Playing,
            "PAUSED_PLAYBACK" => Doing::Paused,
            "TRANSITIONING" => Doing::Loading,
            _ => Doing::Stopped,
        };
        let at = self.ask(&self.transport, AV, "GetPositionInfo", &[], None)?;
        Ok(TvStatus {
            doing,
            position_ms: lan::time_ms(xml_text(&at, "RelTime")),
            duration_ms: lan::time_ms(xml_text(&at, "TrackDuration")),
            address: xml_unescape(xml_text(&at, "TrackURI")),
        })
    }

    /// The kinds of video it says it plays; empty when it does not say.
    pub fn accepted(&self) -> String {
        let Some(connection) = &self.connection else { return String::new() };
        let answer = self.ask(connection, CONNECTION, "GetProtocolInfo", &[], None).unwrap_or_default();
        xml_unescape(xml_text(&answer, "Sink"))
    }

    pub fn volume(&self) -> Option<i32> {
        let answer = self.ask(self.rendering.as_ref()?, RENDERING, "GetVolume", &[("Channel", "Master")], None).ok()?;
        xml_text(&answer, "CurrentVolume").parse().ok()
    }

    pub fn set_volume(&self, volume: i32) -> Done {
        let Some(rendering) = &self.rendering else { return Ok(()) };
        self.ask(rendering, RENDERING, "SetVolume", &[("Channel", "Master"), ("DesiredVolume", &volume.to_string())], None).map(drop)
    }

    fn av(&self, action: &str, values: &[(&str, &str)]) -> Done {
        self.ask(&self.transport, AV, action, values, None).map(drop)
    }

    fn ask(&self, url: &str, service: &str, action: &str, values: &[(&str, &str)], timeout: Option<Duration>) -> Result<String, LinkError> {
        let mut content = String::from("<InstanceID>0</InstanceID>");
        for (k, v) in values {
            content.push_str(&format!("<{k}>{}</{k}>", xml_escape(v)));
        }
        let body = format!(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
             s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
             <u:{action} xmlns:u=\"{service}\">{content}</u:{action}></s:Body></s:Envelope>"
        );
        let headers = [("Content-Type", "text/xml; charset=\"utf-8\"".to_string()), ("SOAPACTION", format!("\"{service}#{action}\""))];
        let answer = lan::send("POST", url, &headers, &body, timeout)?;
        if answer.status != 200 {
            return Err(LinkError::Refused(format!("{action}: {} {}", answer.status, xml_text(&answer.body, "errorCode"))));
        }
        Ok(answer.body)
    }
}

fn describe(v: &Sheet) -> String {
    let (features, measures) = if v.is_live {
        (LIVE_FEATURES, String::new())
    } else {
        // A wrong length would confuse the TV more than none.
        let duration = if v.duration_ms > 0 { format!(" duration=\"{}\"", lan::time_text(v.duration_ms)) } else { String::new() };
        let size = if v.size > 0 { format!(" size=\"{}\"", v.size) } else { String::new() };
        (FEATURES, size + &duration)
    };
    let class = if v.is_live { "object.item.videoItem.videoBroadcast" } else { "object.item.videoItem" };
    format!(
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" \
         xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">\
         <item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>{}</dc:title>\
         <upnp:class>{class}</upnp:class>\
         <res protocolInfo=\"http-get:*:{}:{features}\"{measures}>{}</res></item></DIDL-Lite>",
        xml_escape(v.title), v.mime, xml_escape(v.address)
    )
}

const KIND: &str = "urn:schemas-upnp-org:device:MediaRenderer:1";
const ENOUGH: Duration = Duration::from_millis(1_400);
const NOBODY: Duration = Duration::from_millis(3_500);
const DESCRIBE: Duration = Duration::from_secs(1);
const ASK_AT_MS: [u64; 4] = [0, 300, 1_400, 2_300];

/// The TVs of the network by name, so that each keeps its place in the list. `me` is this phone on the Wi-Fi.
pub fn find(everyone: SocketAddr, me: Option<Ipv4Addr>) -> Vec<TvDevice> {
    let question = format!("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: {KIND}\r\n\r\n");
    let sockets = sockets(me);
    let (tell, told) = mpsc::channel::<Option<TvDevice>>();
    let mut asked_to = HashMap::new();
    let mut found: Vec<TvDevice> = Vec::new();
    let mut waiting = 0;
    let start = Instant::now();
    let mut asked = 0;
    let hear = |waiting: &mut usize, found: &mut Vec<TvDevice>, answer: Option<TvDevice>| {
        *waiting -= 1;
        found.extend(answer);
    };
    loop {
        while let Ok(a) = told.try_recv() {
            hear(&mut waiting, &mut found, a);
        }
        let time = start.elapsed();
        if time >= NOBODY || time >= ENOUGH && !found.is_empty() {
            break;
        }
        if asked < ASK_AT_MS.len() && time >= Duration::from_millis(ASK_AT_MS[asked]) {
            for s in &sockets {
                let _ = s.send_to(question.as_bytes(), everyone);
            }
            asked += 1;
        }
        let mut buf = [0u8; 4096];
        for s in &sockets {
            while let Ok((n, _)) = s.recv_from(&mut buf) {
                let Some(location) = location(&String::from_utf8_lossy(&buf[..n])) else { continue };
                if asked_to.insert(location.clone(), ()).is_none() {
                    waiting += 1;
                    let tell = tell.clone();
                    std::thread::spawn(move || {
                        let _ = tell.send(DlnaTv::open(&location).ok().flatten().map(|(d, _)| d));
                    });
                }
            }
        }
        std::thread::sleep(Duration::from_millis(30));
    }
    let end = Instant::now() + DESCRIBE;
    while waiting > 0 {
        let Ok(a) = told.recv_timeout(end.saturating_duration_since(Instant::now())) else { break };
        hear(&mut waiting, &mut found, a);
    }
    found.sort_by_key(|d| (d.name.to_lowercase(), d.location.clone()));
    found
}

/// Asked through the Wi-Fi: with mobile data or a VPN on, the question would leave by another way.
fn sockets(me: Option<Ipv4Addr>) -> Vec<UdpSocket> {
    let from = [me, Some(Ipv4Addr::UNSPECIFIED)];
    from.into_iter()
        .flatten()
        .filter_map(|ip| {
            let socket = UdpSocket::bind((ip, 0)).ok()?;
            socket.set_nonblocking(true).ok()?;
            if !ip.is_unspecified() {
                socket2::SockRef::from(&socket).set_multicast_if_v4(&ip).ok()?;
            }
            Some(socket)
        })
        .collect()
}

pub fn location(answer: &str) -> Option<String> {
    let line = answer.lines().find(|l| l.get(..9).is_some_and(|p| p.eq_ignore_ascii_case("location:")))?;
    let at = line[9..].trim();
    (!at.is_empty()).then(|| at.to_string())
}
