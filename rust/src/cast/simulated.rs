use std::collections::{HashMap, HashSet};
use std::io::{BufReader, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use super::cast::{Cast, Event, Report, Video};
use super::dlna::{self, DlnaTv};
use super::lan;

const LENGTH_MS: i64 = 1_440_000;
const PART: usize = 1_000_000;
const REFERER: &str = "https://site.test/";
const PIECES: usize = 6;
const PACKET: usize = 188;

struct Ask {
    method: String,
    path: String,
    headers: HashMap<String, String>,
    body: String,
}

fn serve(closed: Arc<AtomicBool>, answer: impl Fn(Ask, &mut TcpStream) -> Option<()> + Send + Sync + 'static) -> String {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let address = format!("http://{}", listener.local_addr().unwrap());
    let answer = Arc::new(answer);
    std::thread::spawn(move || {
        for client in listener.incoming().flatten() {
            if closed.load(Ordering::Acquire) {
                return;
            }
            let answer = answer.clone();
            std::thread::spawn(move || {
                let mut client = client;
                let mut input = BufReader::new(client.try_clone().ok()?);
                let first = lan::line(&mut input).ok()?;
                let mut words = first.split(' ');
                let (method, path) = (words.next()?.to_string(), words.next()?.to_string());
                let headers: HashMap<_, _> = lan::headers_of(&mut input).ok()?.into_iter().collect();
                let mut body = vec![0; headers.get("content-length").and_then(|l| l.parse().ok()).unwrap_or(0)];
                input.read_exact(&mut body).ok()?;
                answer(Ask { method, path, headers, body: String::from_utf8_lossy(&body).into_owned() }, &mut client)
            });
        }
    });
    address
}

fn reply(client: &mut TcpStream, status: &str, body: &[u8], more: &str, size: usize) -> Option<()> {
    client.write_all(format!("HTTP/1.1 {status}\r\nContent-Length: {size}\r\n{more}Connection: close\r\n\r\n").as_bytes()).ok()?;
    client.write_all(body).ok()
}

struct Site {
    address: String,
    video: Arc<Vec<u8>>,
    cuts: Arc<Mutex<HashSet<String>>>,
    busy: Arc<Mutex<HashSet<String>>>,
    down: Arc<AtomicBool>,
    closed: Arc<AtomicBool>,
    slow_ms: Arc<AtomicU64>,
    /// How many connections the account allows, and how many are open.
    allowed: Arc<AtomicUsize>,
    open: Arc<AtomicUsize>,
    /// Closes every channel that is being sent.
    cut_live: Arc<AtomicUsize>,
    /// The channels accept the connection and send nothing.
    mute: Arc<AtomicBool>,
    /// Takes a second connection, and leaves it waiting until the first one closes.
    in_line: Arc<AtomicBool>,
    /// Nothing from here on is sent. Otherwise the system may take in the whole video, which is small,
    /// and an outage would cut nothing.
    held_from: Arc<AtomicUsize>,
}

/// One connection of the account, for as long as it is open.
struct Seat(Arc<AtomicUsize>);

impl Drop for Seat {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

fn gone(client: &TcpStream) -> bool {
    client.set_nonblocking(true).unwrap();
    let n = client.peek(&mut [0]);
    client.set_nonblocking(false).unwrap();
    matches!(n, Ok(0)) || n.is_err_and(|e| e.kind() != std::io::ErrorKind::WouldBlock)
}

/// A piece of a channel: every packet says which channel it is and its number.
fn broadcast(channel: u8, from: u32, packets: u32) -> Vec<u8> {
    (from..from + packets)
        .flat_map(|n| {
            let mut p = [channel; PACKET];
            p[..4].copy_from_slice(&[0x47, 0x01, 0x00, 0x10]);
            p[4..8].copy_from_slice(&n.to_be_bytes());
            p
        })
        .collect()
}

fn channel_of(path: &str) -> u8 {
    path.rsplit_once('.').map_or(path, |(p, _)| p).bytes().filter(u8::is_ascii_digit).next_back().unwrap_or(b'0')
}

fn sample(path: &str) -> Option<Vec<u8>> {
    std::fs::read(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/samples").join(path)).ok()
}

impl Site {
    fn new() -> Self {
        let mut video: Vec<u8> = (0..188u64 * 16_002).map(|i| (i.wrapping_mul(0x9E37_79B9_7F4A_7C15) >> 56) as u8).collect();
        video.iter_mut().step_by(188).for_each(|b| *b = 0x47);
        video[4..8].copy_from_slice(b"ftyp");
        let video = Arc::new(video);
        let (cuts, busy) = (Arc::new(Mutex::new(HashSet::new())), Arc::new(Mutex::new(HashSet::new())));
        let (down, closed) = (Arc::new(AtomicBool::new(false)), Arc::new(AtomicBool::new(false)));
        let (v, c, b, d) = (video.clone(), cuts.clone(), busy.clone(), down.clone());
        let slow_ms = Arc::new(AtomicU64::new(0));
        let (allowed, open) = (Arc::new(AtomicUsize::new(2)), Arc::new(AtomicUsize::new(0)));
        let (cut_live, mute) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicBool::new(false)));
        let (slow, most, now, cut, quiet) = (slow_ms.clone(), allowed.clone(), open.clone(), cut_live.clone(), mute.clone());
        let in_line = Arc::new(AtomicBool::new(false));
        let (line, turns) = (in_line.clone(), Arc::new(AtomicUsize::new(0)));
        let held_from = Arc::new(AtomicUsize::new(usize::MAX));
        let held = held_from.clone();
        let born = Instant::now();
        let address = serve(closed.clone(), move |ask, client| {
            if d.load(Ordering::Acquire) {
                return None;
            }
            if ask.path.starts_with("/player_api.php?username=u&password=p") {
                let text = format!("{{\"user_info\":{{\"max_connections\":\"{}\"}}}}", most.load(Ordering::Acquire));
                return reply(client, "200 OK", text.as_bytes(), "", text.len());
            }
            if !ask.path.contains("ep1") {
                std::thread::sleep(Duration::from_millis(slow.load(Ordering::Acquire)));
            }
            let _turn = if line.load(Ordering::Acquire) && ask.path.starts_with("/movie/") {
                while turns.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).is_err() {
                    if gone(client) {
                        return None;
                    }
                    std::thread::sleep(Duration::from_millis(20));
                }
                Some(Seat(turns.clone()))
            } else {
                None
            };
            let single = most.load(Ordering::Acquire) == 1;
            let _seat = if ask.path.contains("/u/p/") {
                let seat = Seat(now.clone());
                if now.fetch_add(1, Ordering::AcqRel) >= most.load(Ordering::Acquire) && single {
                    return reply(client, "403 Forbidden", b"", "", 0);
                }
                Some(seat)
            } else {
                None
            };
            if ask.path.starts_with("/live/") && ask.path.ends_with(".ts") && !ask.path.contains("gone") {
                // Cut in the middle of a packet, as real ones are.
                client.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n").ok()?;
                let mine = cut.load(Ordering::Acquire);
                let mut n = born.elapsed().as_millis() as u32;
                client.write_all(&broadcast(channel_of(&ask.path), n, 40)[60..]).ok()?;
                n += 40;
                loop {
                    if cut.load(Ordering::Acquire) != mine || d.load(Ordering::Acquire) {
                        return client.write_all(&[0x47; 70]).ok();
                    }
                    if !quiet.load(Ordering::Acquire) {
                        client.write_all(&broadcast(channel_of(&ask.path), n, 40)).ok()?;
                        n += 40;
                    }
                    if gone(client) {
                        return None;
                    }
                    std::thread::sleep(Duration::from_millis(40));
                }
            }
            let piece = v.len() / PIECES;
            let content = if ask.headers.get("referer").map(String::as_str) != Some(REFERER) {
                None
            } else if let Some(p) = ask.path.strip_prefix("/hls/") {
                sample(p)
            } else if ask.path.starts_with("/movie/u/p/bad") {
                Some(vec![0; 300_000])
            } else if ask.path.contains("gone") {
                return reply(client, "404 Not Found", b"", "", 0);
            } else if ask.path.ends_with(".mp4") || ask.path.ends_with(".mkv") {
                Some(v.to_vec())
            } else if ask.path == "/media.m3u8" {
                Some((0..PIECES).map(|i| format!("#EXTINF:4,\ns{i}.ts\n")).chain(["#EXT-X-ENDLIST\n".to_string()]).collect::<String>().into_bytes())
            } else if ask.path.starts_with("/live/") {
                // A second each, the last five.
                let last = born.elapsed().as_secs() as u32 + 5;
                let name = channel_of(&ask.path) as char;
                let list: String = (last - 5..last).map(|i| format!("#EXTINF:1,\n/piece/{name}/{i}.ts\n")).collect();
                Some(format!("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:{}\n{list}", last - 5).into_bytes())
            } else if let Some((name, i)) = ask.path.strip_prefix("/piece/").and_then(|p| p.trim_end_matches(".ts").split_once('/')) {
                Some(broadcast(name.as_bytes()[0], i.parse::<u32>().ok()? * 200, 200))
            } else if ask.path.ends_with(".ts") {
                let i: usize = ask.path.trim_start_matches("/s").trim_end_matches(".ts").parse().ok()?;
                Some(v[i * piece..(i + 1) * piece].to_vec())
            } else {
                None
            };
            if b.lock().unwrap().remove(&ask.path) {
                return reply(client, "429 Too Many Requests", b"", "", 0);
            }
            let Some(content) = content else { return reply(client, "403 Forbidden", b"", "", 0) };
            if ask.method == "HEAD" {
                return reply(client, "200 OK", b"", "Content-Type: application/octet-stream\r\n", content.len());
            }
            let Some(range) = ask.headers.get("range") else { return reply(client, "200 OK", &content, "", content.len()) };
            let (from, to) = super::server::range(Some(range), content.len() as u64)?;
            let part = &content[from as usize..to as usize];
            let sent = if part.len() > 1_000 && c.lock().unwrap().remove(&ask.path) { &part[..part.len() / 2] } else { part };
            if part.len() > 1_000 && ask.path.contains("/u/p/") {
                // Slowly, so that the connection lasts.
                let more = format!("Content-Range: bytes {from}-{}/{}\r\n", to - 1, content.len());
                let head = format!("HTTP/1.1 206 Partial Content\r\nContent-Length: {}\r\n{more}Connection: close\r\n\r\n", part.len());
                client.write_all(head.as_bytes()).ok()?;
                for (i, chunk) in sent.chunks(50_000).enumerate() {
                    while from as usize + i * 50_000 >= held.load(Ordering::Acquire) {
                        if gone(client) || d.load(Ordering::Acquire) {
                            return None;
                        }
                        std::thread::sleep(Duration::from_millis(20));
                    }
                    client.write_all(chunk).ok()?;
                    if gone(client) || d.load(Ordering::Acquire) {
                        return None;
                    }
                    std::thread::sleep(Duration::from_millis(if single { 50 } else { 5 }));
                }
                return Some(());
            }
            reply(client, "206 Partial Content", sent, &format!("Content-Range: bytes {from}-{}/{}\r\n", to - 1, content.len()), part.len())
        });
        Site { address, video, cuts, busy, down, closed, slow_ms, allowed, open, cut_live, mute, in_line, held_from }
    }
}

struct Screen {
    state: &'static str,
    base: i64,
    since: Instant,
    frozen: bool,
    address: String,
    title: String,
    mime: String,
    length_ms: i64,
    queued: Option<(String, String)>,
    received: Option<Vec<u8>>,
    /// Of a channel: the last packets, and when one with picture came.
    packets: Vec<u8>,
    pictures: usize,
    volume: String,
    orders: Vec<String>,
}

struct Tv {
    samsung: bool,
    queue: bool,
    screen: Mutex<Screen>,
    exits: AtomicUsize,
    opened: AtomicU64,
    off: AtomicBool,
    keeps_queue: AtomicBool,
    stubborn: AtomicBool,
    /// Told to go to the next, it says yes and stays where it is.
    deaf_to_next: AtomicBool,
    /// Given another address outright, it closes the player and opens it again.
    reopens: AtomicBool,
    closes_between: AtomicBool,
    lost_seeks: AtomicUsize,
    closed: Arc<AtomicBool>,
    after_first_part: Mutex<Option<Box<dyn FnOnce() + Send>>>,
    location: Mutex<String>,
    radio: UdpSocket,
}

impl Tv {
    fn new(samsung: bool, queue: bool) -> Arc<Tv> {
        let tv = Arc::new(Tv {
            samsung,
            queue,
            screen: Mutex::new(Screen {
                state: "NO_MEDIA_PRESENT", base: 0, since: Instant::now(), frozen: false, address: String::new(), title: String::new(), mime: String::new(),
                length_ms: LENGTH_MS, queued: None, received: None, packets: Vec::new(), pictures: 0, volume: "20".into(), orders: Vec::new(),
            }),
            exits: AtomicUsize::new(0),
            opened: AtomicU64::new(0),
            off: AtomicBool::new(false),
            keeps_queue: AtomicBool::new(false),
            stubborn: AtomicBool::new(false),
            deaf_to_next: AtomicBool::new(false),
            reopens: AtomicBool::new(false),
            closes_between: AtomicBool::new(false),
            lost_seeks: AtomicUsize::new(0),
            closed: Arc::new(AtomicBool::new(false)),
            after_first_part: Mutex::new(None),
            location: Mutex::default(),
            radio: UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap(),
        });
        let me = tv.clone();
        let web = serve(tv.closed.clone(), move |ask, client| {
            if me.off.load(Ordering::Acquire) {
                return None;
            }
            let (ok, text) = match (ask.method.as_str(), ask.path.as_str()) {
                ("GET", "/orders.xml") => (true, if me.queue { "<name>SetNextAVTransportURI</name>" } else { "<name>Play</name>" }.to_string()),
                ("GET", _) => (true, "<root><device><friendlyName>Test TV &amp; room</friendlyName><serviceList>\
                    <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/som</controlURL></service>\
                    <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/av</controlURL>\
                    <SCPDURL>/orders.xml</SCPDURL></service></serviceList></device></root>".to_string()),
                _ => me.obey(&ask),
            };
            reply(client, if ok { "200 OK" } else { "500 Internal Server Error" }, text.as_bytes(), "", text.len())
        });
        let location = format!("{web}/desc.xml");
        *tv.location.lock().unwrap() = location.clone();
        let me = tv.clone();
        std::thread::spawn(move || while !me.closed.load(Ordering::Acquire) {
            me.check_end();
            std::thread::sleep(Duration::from_millis(50));
        });
        let me = tv.clone();
        tv.radio.set_read_timeout(Some(Duration::from_millis(200))).unwrap();
        std::thread::spawn(move || {
            let mut buf = [0; 2048];
            while !me.closed.load(Ordering::Acquire) {
                let Ok((n, from)) = me.radio.recv_from(&mut buf) else { continue };
                if buf[..n].starts_with(b"M-SEARCH") {
                    for at in [location.as_str(), "http://127.0.0.1:1/desc.xml", "strange"] {
                        let _ = me.radio.send_to(format!("HTTP/1.1 200 OK\r\nLOCATION: {at}\r\n\r\n").as_bytes(), from);
                    }
                }
            }
        });
        tv
    }

    fn at(s: &Screen) -> i64 {
        (s.base + if s.state == "PLAYING" && !s.frozen { s.since.elapsed().as_millis() as i64 } else { 0 }).min(s.length_ms)
    }
    fn become_(s: &mut Screen, state: &'static str, at: i64) {
        (s.state, s.base, s.since, s.frozen) = (state, at, Instant::now(), false);
    }
    fn position(&self) -> i64 {
        Self::at(&self.screen.lock().unwrap())
    }
    fn state(&self) -> &'static str {
        self.screen.lock().unwrap().state
    }
    fn jump(&self, to: i64) {
        let mut s = self.screen.lock().unwrap();
        let state = s.state;
        Self::become_(&mut s, state, to);
    }
    fn remote(&self, state: &'static str) {
        let mut s = self.screen.lock().unwrap();
        let at = if state == "STOPPED" { 0 } else { Self::at(&s) };
        Self::become_(&mut s, state, at);
    }
    /// Play on the remote after a long pause: the TV asks for the video again, and gives up.
    fn play_in_vain(&self, shows_it: bool) {
        let turn = self.opened.load(Ordering::Acquire);
        let address = {
            let mut s = self.screen.lock().unwrap();
            if shows_it {
                Self::become_(&mut s, "TRANSITIONING", 0);
            }
            s.address.clone()
        };
        if shows_it {
            // Long enough for the phone to see it.
            std::thread::sleep(Duration::from_millis(4_000));
        } else {
            let url = url::Url::parse(&address).unwrap();
            let mut socket = TcpStream::connect((url.host_str().unwrap(), url.port().unwrap())).unwrap();
            socket.write_all(format!("GET {} HTTP/1.1\r\nHost: tv\r\nRange: bytes=0-9\r\n\r\n", url.path()).as_bytes()).unwrap();
            lan::line(&mut BufReader::new(socket)).unwrap();
        }
        // Unless it was given the video again meanwhile.
        if self.opened.load(Ordering::Acquire) == turn {
            self.remote("STOPPED");
        }
    }

    /// The Wi-Fi goes away: the TV keeps the picture and goes on waiting for what will never come.
    fn lose_wifi(&self) {
        self.off.store(true, Ordering::Release);
        self.opened.fetch_add(1, Ordering::AcqRel);
        let mut s = self.screen.lock().unwrap();
        (s.base, s.since, s.frozen) = (Self::at(&s), Instant::now(), true);
    }
    fn orders(&self, name: &str) -> usize {
        self.screen.lock().unwrap().orders.iter().filter(|o| *o == name).count()
    }
    fn exits(&self) -> usize {
        self.exits.load(Ordering::Acquire)
    }
    fn received(&self, video: &[u8]) -> bool {
        self.screen.lock().unwrap().received.as_deref() == Some(video)
    }

    fn leave(&self, s: &mut Screen) {
        if s.state != "STOPPED" && s.state != "NO_MEDIA_PRESENT" {
            self.exits.fetch_add(1, Ordering::AcqRel);
        }
        Self::become_(s, "STOPPED", 0);
    }

    fn check_end(self: &Arc<Self>) {
        let mut s = self.screen.lock().unwrap();
        if s.state == "PLAYING" && Self::at(&s) >= s.length_ms && !self.next(&mut s) {
            self.leave(&mut s);
        }
    }

    fn press_next(self: &Arc<Self>) -> bool {
        self.next(&mut self.screen.lock().unwrap())
    }

    /// Forward and back on the remote: the TV asks for another part of the same file by itself.
    fn remote_seek(&self, to: i64, video: &[u8]) {
        let address = {
            let mut s = self.screen.lock().unwrap();
            let state = s.state;
            Self::become_(&mut s, state, to);
            s.address.clone()
        };
        self.opened.fetch_add(1, Ordering::AcqRel);
        let from = (video.len() as i64 * to / LENGTH_MS) as usize;
        let url = url::Url::parse(&address).unwrap();
        let mut socket = TcpStream::connect((url.host_str().unwrap(), url.port().unwrap())).unwrap();
        socket.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
        socket.write_all(format!("GET {} HTTP/1.1\r\nHost: tv\r\nRange: bytes={from}-\r\n\r\n", url.path()).as_bytes()).unwrap();
        let mut input = BufReader::new(socket);
        assert!(lan::line(&mut input).unwrap().contains(" 206 "));
        lan::headers_of(&mut input).unwrap();
        let mut got = vec![0; (video.len() - from).min(200_000)];
        input.read_exact(&mut got).expect("the part the remote asked for");
        assert!(got == video[from..from + got.len()], "another part of the video");
    }

    /// Watches a channel until it ends. Everything must come in whole packets, all of the same channel.
    fn tune(&self, input: &mut impl Read, mine: impl Fn() -> bool) -> Option<()> {
        let mut packet = [0; PACKET];
        loop {
            input.read_exact(&mut packet).ok()?;
            if !mine() {
                return Some(());
            }
            assert_eq!(packet[0], 0x47, "a packet cut in the middle");
            let mut s = self.screen.lock().unwrap();
            if s.state == "TRANSITIONING" {
                Self::become_(&mut s, "PLAYING", 0);
            }
            if packet[1] != 0x1F {
                s.pictures += 1;
                s.packets.push(packet[100]);
            }
        }
    }

    fn pictures(&self) -> usize {
        self.screen.lock().unwrap().pictures
    }

    fn next(self: &Arc<Self>, s: &mut Screen) -> bool {
        let Some((uri, about)) = s.queued.take() else { return false };
        Self::take(s, uri, &about);
        self.open(s);
        true
    }

    fn take(s: &mut Screen, uri: String, about: &str) {
        let between = |a: &str, b: &str| about.split(a).nth(1).and_then(|t| t.split(b).next()).unwrap_or("").to_string();
        s.address = uri;
        s.length_ms = Some(lan::time_ms(&between(" duration=\"", "\""))).filter(|l| *l > 0).unwrap_or(LENGTH_MS);
        s.mime = between("http-get:*:", ":");
        s.title = lan::xml_unescape(lan::xml_text(about, "title"));
        s.received = None;
        s.packets.clear();
        s.pictures = 0;
    }

    fn open(self: &Arc<Self>, s: &mut Screen) {
        Self::become_(s, "TRANSITIONING", 0);
        let turn = self.opened.fetch_add(1, Ordering::AcqRel) + 1;
        let (me, address, mime) = (self.clone(), s.address.clone(), s.mime.clone());
        std::thread::spawn(move || {
            if me.download(turn, &address, &mime).is_none() && me.samsung && me.opened.load(Ordering::Acquire) == turn {
                let mut s = me.screen.lock().unwrap();
                // To a TV, a broadcast that is over is a video like any other: the queue goes on.
                if mime == "video/mp2t" && me.next(&mut s) {
                    return;
                }
                let what = format!("(cut {})", s.title);
                s.orders.push(what);
                me.leave(&mut s);
            }
        });
    }

    fn obey(self: &Arc<Self>, ask: &Ask) -> (bool, String) {
        let action = ask.headers.get("soapaction").and_then(|a| a.split('#').nth(1)).unwrap_or("").trim_matches('"').to_string();
        self.check_end();
        let mut s = self.screen.lock().unwrap();
        if !action.starts_with("Get") {
            s.orders.push(action.clone());
        }
        let value = |tag: &str| lan::xml_unescape(lan::xml_text(&ask.body, tag));
        let no = |code: u32| (false, format!("<errorCode>{code}</errorCode>"));
        let mut answer = String::new();
        match action.as_str() {
            "SetAVTransportURI" => {
                if s.state == "PLAYING" && !self.samsung {
                    return no(705);
                }
                if self.reopens.load(Ordering::Acquire) {
                    self.leave(&mut s);
                }
                Self::take(&mut s, value("CurrentURI"), &value("CurrentURIMetaData"));
                if !self.keeps_queue.load(Ordering::Acquire) {
                    s.queued = None;
                }
                self.opened.fetch_add(1, Ordering::AcqRel);
                Self::become_(&mut s, "STOPPED", 0);
            }
            "SetNextAVTransportURI" if !self.queue => return no(401),
            "SetNextAVTransportURI" if value("NextURI").is_empty() => {
                if self.stubborn.load(Ordering::Acquire) {
                    return no(402);
                }
                s.queued = None;
            }
            "SetNextAVTransportURI" => s.queued = Some((value("NextURI"), value("NextURIMetaData"))),
            "Next" if !self.queue => return no(401),
            "Next" if self.deaf_to_next.load(Ordering::Acquire) => {}
            "Next" => return if self.next(&mut s) { (true, String::new()) } else { no(711) },
            "Play" if s.state == "PAUSED_PLAYBACK" => {
                let at = Self::at(&s);
                Self::become_(&mut s, "PLAYING", at);
            }
            "Play" => self.open(&mut s),
            "Pause" if s.state == "PLAYING" => {
                let at = Self::at(&s);
                Self::become_(&mut s, "PAUSED_PLAYBACK", at);
            }
            "Stop" => self.leave(&mut s),
            "Seek" if self.lost_seeks.load(Ordering::Acquire) > 0 => {
                self.lost_seeks.fetch_sub(1, Ordering::AcqRel);
            }
            "Seek" if matches!(s.state, "PLAYING" | "PAUSED_PLAYBACK") => {
                let state = s.state;
                Self::become_(&mut s, state, lan::time_ms(&value("Target")));
            }
            "Pause" | "Seek" => return no(701),
            "SetVolume" => s.volume = value("DesiredVolume"),
            "GetVolume" => answer = format!("<CurrentVolume>{}</CurrentVolume>", s.volume),
            "GetTransportInfo" => {
                answer = format!("<CurrentTransportState>{}</CurrentTransportState>", s.state);
                if self.closes_between.swap(false, Ordering::AcqRel) {
                    Self::become_(&mut s, "STOPPED", 0);
                }
            }
            "GetPositionInfo" => answer = format!(
                "<TrackDuration>{}</TrackDuration><TrackURI>{}</TrackURI><RelTime>{}</RelTime>",
                lan::time_text(s.length_ms), lan::xml_escape(&s.address), lan::time_text(Self::at(&s))
            ),
            _ => return no(401),
        }
        (true, format!("<s:Envelope><s:Body><u:{action}Response>{answer}</u:{action}Response></s:Body></s:Envelope>"))
    }

    fn download(&self, turn: u64, address: &str, mime: &str) -> Option<()> {
        let mine = || self.opened.load(Ordering::Acquire) == turn;
        let url = url::Url::parse(address).ok()?;
        let mut all: Vec<u8> = Vec::new();
        let mut total = usize::MAX;
        while all.len() < total && mine() {
            let mut socket = TcpStream::connect((url.host_str()?, url.port()?)).ok()?;
            let ask = format!("GET {} HTTP/1.1\r\nHost: tv\r\nRange: bytes={}-{}\r\n\r\n", url.path(), all.len(), all.len() + PART - 1);
            socket.write_all(ask.as_bytes()).ok()?;
            let mut input = BufReader::new(socket);
            let first = lan::line(&mut input).ok()?;
            let headers: HashMap<_, _> = lan::headers_of(&mut input).ok()?.into_iter().collect();
            if first.contains(" 200 ") && !headers.contains_key("content-length") {
                assert!(headers["contentfeatures.dlna.org"].contains("OP=00"));
                assert_eq!((mime, headers["content-type"].as_str()), ("video/mp2t", "video/mp2t"));
                return self.tune(&mut input, mine);
            }
            if !first.contains(" 206 ") {
                return None;
            }
            assert!(headers.contains_key("contentfeatures.dlna.org"));
            total = headers["content-range"].rsplit('/').next()?.parse().ok()?;
            let size: usize = headers["content-length"].parse().ok()?;
            let mut first = vec![0; size.min(1_000)];
            input.read_exact(&mut first).ok()?;
            if self.state() == "TRANSITIONING" {
                let plays = headers["content-type"] == mime && match mime {
                    "video/mp4" => &first[4..8] == b"ftyp" && !first.windows(4).any(|w| w == b"mvex"),
                    "video/mp2t" => first[0] == 0x47 && first[188] == 0x47,
                    _ => false,
                };
                std::thread::sleep(Duration::from_millis(400));
                let mut s = self.screen.lock().unwrap();
                if !mine() {
                    return Some(());
                }
                Self::become_(&mut s, if plays { "PLAYING" } else { "STOPPED" }, 0);
                if !plays {
                    return Some(());
                }
            }
            all.extend(first);
            let mut rest = vec![0; size - size.min(1_000)];
            input.read_exact(&mut rest).ok()?;
            all.extend(rest);
            if all.len() == PART {
                if let Some(what) = self.after_first_part.lock().unwrap().take() {
                    what();
                }
            }
        }
        if mine() {
            self.screen.lock().unwrap().received = Some(all);
        }
        Some(())
    }
}

struct Bench {
    tv: Arc<Tv>,
    site: Site,
    cast: Cast,
    seen: Mutex<Vec<Event>>,
    series: Vec<&'static str>,
    resume: HashMap<&'static str, i64>,
}

impl Bench {
    fn new(samsung: bool, queue: bool, series: &[&'static str]) -> Bench {
        let tv = Tv::new(samsung, queue);
        let site = Site::new();
        let found = dlna::find(SocketAddr::from(([127, 0, 0, 1], tv.radio.local_addr().unwrap().port())), None);
        assert_eq!(found.iter().map(|d| d.name.as_str()).collect::<Vec<_>>(), ["Test TV & room"]);
        let cast = Cast::connect(&found[0].location, None).unwrap();
        Bench { tv, site, cast, seen: Mutex::default(), series: series.to_vec(), resume: HashMap::new() }
    }

    /// With an account that allows a single connection, as most do.
    fn single(samsung: bool, queue: bool, series: &[&'static str]) -> Bench {
        let b = Bench::new(samsung, queue, series);
        b.site.allowed.store(1, Ordering::Release);
        b
    }

    fn episode(&self, id: &str) -> Video {
        let path = match id {
            "hls" => "media.m3u8".to_string(),
            "together" | "apart" | "ts" => format!("hls/{id}/h.m3u8"),
            _ if id.starts_with("channel") => format!("live/u/p/{id}.ts"),
            _ if id.starts_with("list") => format!("live/u/p/{id}.m3u8"),
            _ => format!("movie/u/p/{id}.mp4"),
        };
        Video {
            id: id.into(),
            title: format!("Series & <{id}>"),
            url: format!("{}/{path}", self.site.address),
            user_agent: Some("Test".into()),
            headers: HashMap::from([("Referer".to_string(), REFERER.to_string())]),
            live: path.starts_with("live/"),
            resume_ms: self.resume.get(id).copied().unwrap_or(0),
            goes_on: !path.starts_with("live/") && !id.starts_with("film"),
        }
    }

    /// The provider's internet goes away with the video halfway.
    fn goes_down_after_the_first_part(&self) {
        self.site.held_from.store(2 * PART, Ordering::Release);
        let (down, held) = (self.site.down.clone(), self.site.held_from.clone());
        *self.tv.after_first_part.lock().unwrap() = Some(Box::new(move || {
            down.store(true, Ordering::Release);
            // Whoever was waiting has noticed by the time it may go on.
            std::thread::sleep(Duration::from_millis(200));
            held.store(usize::MAX, Ordering::Release);
        }));
    }

    fn title(&self) -> String {
        self.tv.screen.lock().unwrap().title.clone()
    }

    /// Waits for `n` more packets with picture.
    fn sees(&self, what: &str, n: usize) {
        let from = self.tv.pictures();
        self.wait(what, 15, |_| self.tv.pictures() > from + n || self.tv.pictures() < from);
    }

    fn after(&self, id: &str) -> Option<Video> {
        let i = self.series.iter().position(|s| *s == id)?;
        self.series.get(i + 1).map(|n| self.episode(n))
    }

    fn look(&self) -> Report {
        let r = self.cast.report();
        for e in &r.events {
            match e {
                Event::WantsNext { id } => self.cast.set_next(id, self.after(id)),
                Event::Ended { id } => {
                    self.seen.lock().unwrap().push(e.clone());
                    if let Some(next) = self.after(id).filter(|v| v.goes_on) {
                        self.cast.load(next, 0, true);
                    }
                }
                _ => self.seen.lock().unwrap().push(e.clone()),
            }
        }
        r
    }

    fn wait(&self, what: &str, seconds: u64, ready: impl Fn(&Report) -> bool) {
        let end = Instant::now() + Duration::from_secs(seconds);
        loop {
            let r = self.look();
            if ready(&r) {
                return;
            }
            assert!(Instant::now() < end, "it did not happen: {what}; {r:?} tv={} {:?} {:?}", self.tv.state(), self.tv.screen.lock().unwrap().orders, self.seen);
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    fn pass(&self, ms: u64) {
        let end = Instant::now() + Duration::from_millis(ms);
        while Instant::now() < end {
            self.look();
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    fn watch(&self, id: &str, from_ms: i64) {
        self.cast.load(self.episode(id), from_ms, true);
        self.wait(&format!("play {id}"), 15, |r| on(r, id));
        assert_eq!(self.tv.state(), "PLAYING");
    }

    fn events(&self) -> Vec<Event> {
        self.seen.lock().unwrap().clone()
    }
}

impl Drop for Bench {
    fn drop(&mut self) {
        self.cast.disconnect();
        std::thread::sleep(Duration::from_millis(300));
        self.tv.closed.store(true, Ordering::Release);
        self.site.closed.store(true, Ordering::Release);
    }
}

fn on(r: &Report, id: &str) -> bool {
    r.video_id == id && r.playing && !r.loading
}

fn ended(id: &str) -> Event {
    Event::Ended { id: id.into() }
}

#[test]
fn sends_the_whole_video_from_the_right_moment() {
    let b = Bench::new(false, false, &[]);
    b.site.cuts.lock().unwrap().insert("/movie/u/p/ep1.mp4".into());
    b.watch("ep1", 60_000);
    assert_eq!(b.tv.screen.lock().unwrap().title, "Series & <ep1>");
    b.wait("go to 1 minute", 5, |_| (60_000..75_000).contains(&b.tv.position()));
    b.wait("receive everything", 20, |_| b.tv.received(&b.site.video));
    assert!(b.site.cuts.lock().unwrap().is_empty());
}

#[test]
fn the_app_and_the_remote_agree() {
    let b = Bench::new(false, false, &[]);
    b.watch("ep1", 0);
    b.cast.set_playing(false);
    b.wait("pause from the app", 5, |_| b.tv.state() == "PAUSED_PLAYBACK");
    b.cast.set_playing(true);
    b.wait("go on from the app", 5, |_| b.tv.state() == "PLAYING");
    for m in 1..=5 {
        b.cast.seek(m * 60_000);
    }
    b.wait("seek", 5, |_| (300_000..315_000).contains(&b.tv.position()));
    assert_eq!(b.tv.orders("Seek"), 1, "only the last touch goes to the TV");
    b.pass(2_000);
    b.tv.remote("PAUSED_PLAYBACK");
    b.wait("see the pause of the remote", 5, |r| !r.playing);
    b.tv.remote("PLAYING");
    b.wait("see the remote go on", 5, |r| r.playing && (300_000..325_000).contains(&r.position_ms));
    b.cast.set_volume(35);
    let link = DlnaTv::open(&b.tv.location.lock().unwrap()).unwrap().unwrap().1;
    b.wait("change the volume", 5, |r| r.volume == 35 && link.volume() == Some(35));
}

#[test]
fn stopping_with_the_remote_is_not_the_end() {
    let b = Bench::new(false, false, &["ep1", "ep2"]);
    b.watch("ep1", 0);
    b.pass(1_600);
    b.tv.jump(LENGTH_MS - 4_000);
    b.wait("go on to episode 2", 20, |r| on(r, "ep2"));
    assert_eq!(b.events(), [ended("ep1")]);
    b.pass(2_000);
    b.tv.remote("STOPPED");
    b.wait("see the stop", 5, |r| !r.playing && r.connected);
    assert_eq!(b.events(), [ended("ep1")]);
}

fn paused_for_long(id: &str) -> Bench {
    let b = Bench::single(true, true, &["ep1", "ep2"]);
    b.watch(id, if id.starts_with("channel") { 0 } else { 120_000 });
    b.pass(2_500);
    b.tv.remote("PAUSED_PLAYBACK");
    b.wait("see the pause", 5, |r| !r.playing);
    b.pass(3_500);
    b
}

fn is_back(b: &Bench, id: &str) {
    b.wait("back on the TV", 15, |r| on(r, id) && b.tv.state() == "PLAYING");
    if !id.starts_with("channel") {
        b.wait("at the same place", 5, |_| (119_000..140_000).contains(&b.tv.position()));
    }
    assert_eq!(b.events(), []);
}

fn plays_after_the_tv_gave_up(id: &str, shows_it: bool) {
    let b = paused_for_long(id);
    b.tv.remote("STOPPED");
    b.pass(8_000);
    assert_eq!((b.tv.state(), b.tv.orders("SetAVTransportURI")), ("STOPPED", 1), "nobody asked for it");
    b.tv.play_in_vain(shows_it);
    is_back(&b, id);
}

#[test]
fn the_remote_plays_an_episode_after_a_long_pause() {
    plays_after_the_tv_gave_up("ep1", false);
}

#[test]
fn the_remote_plays_a_film_after_a_long_pause() {
    plays_after_the_tv_gave_up("film1", true);
}

#[test]
fn the_remote_plays_a_channel_after_a_long_pause() {
    plays_after_the_tv_gave_up("channel1", false);
}

fn goes_on_after_an_error(shows_it: bool) {
    let b = paused_for_long("ep1");
    b.tv.play_in_vain(shows_it);
    is_back(&b, "ep1");
    // Going well again, stopping is up to the person.
    b.pass(6_000);
    b.tv.remote("STOPPED");
    b.pass(8_000);
    assert_eq!((b.tv.state(), b.tv.orders("SetAVTransportURI")), ("STOPPED", 2));
}

#[test]
fn a_long_pause_that_ends_in_an_error_goes_on() {
    goes_on_after_an_error(false);
}

#[test]
fn a_long_pause_that_ends_while_opening_goes_on() {
    goes_on_after_an_error(true);
}

#[test]
fn a_tv_that_went_elsewhere_after_a_pause_is_left_alone() {
    let b = paused_for_long("ep1");
    b.tv.remote("STOPPED");
    b.pass(4_000);
    b.tv.screen.lock().unwrap().address = "http://other/video.mp4".into();
    b.tv.remote("PLAYING");
    b.pass(8_000);
    assert_eq!(b.tv.orders("SetAVTransportURI"), 1);
    // The app still brings it back.
    b.cast.set_playing(true);
    is_back(&b, "ep1");
}

#[test]
fn every_kind_of_playlist_becomes_one_file() {
    let b = Bench::new(false, false, &[]);
    for p in ["/hls/together/h.m3u8", "/hls/together/3.jpg", "/hls/apart/1_2.m4s", "/hls/ts/4.webp"] {
        b.site.busy.lock().unwrap().insert(p.into());
    }
    b.watch("hls", 0);
    b.wait("receive the list", 20, |_| b.tv.received(&b.site.video));
    assert!(b.tv.screen.lock().unwrap().address.ends_with(".ts"));
    for id in ["together", "apart", "ts"] {
        b.watch(id, 5_000);
        b.wait(id, 20, |_| b.tv.screen.lock().unwrap().received.is_some());
        b.wait("go to the place", 5, |r| b.tv.position() >= 5_000 && (r.duration_ms - 12_000).abs() <= 200);
        let s = b.tv.screen.lock().unwrap();
        let file = s.received.as_ref().unwrap();
        if id == "ts" {
            assert_eq!(s.mime, "video/mp2t");
            assert_eq!(*file, (0..6).flat_map(|i| sample(&format!("ts/{i}.webp")).unwrap()).collect::<Vec<_>>());
            continue;
        }
        assert_eq!(s.mime, "video/mp4");
        let kinds = samples(file);
        assert_eq!(kinds.len(), 2);
        let pictures = &kinds["vide"];
        assert_eq!(pictures.len(), 12 * 24);
        for &(from, size) in pictures {
            let mut at = from;
            while at < from + size {
                let n = int(file, at);
                assert!((1..=size).contains(&n));
                at += 4 + n;
            }
            assert_eq!(at, from + size);
        }
    }
    assert!(b.site.busy.lock().unwrap().is_empty());
}

fn int(b: &[u8], at: usize) -> usize {
    u32::from_be_bytes(b[at..at + 4].try_into().unwrap()) as usize
}

fn find(b: &[u8], within: (usize, usize), kind: &str) -> Vec<(usize, usize)> {
    let mut all = Vec::new();
    let mut at = within.0;
    while at + 8 <= within.1 {
        let size = match int(b, at) {
            1 => within.1 - at,
            s => s,
        };
        assert!(size >= 8 && at + size <= within.1, "strange box at {at}");
        if &b[at + 4..at + 8] == kind.as_bytes() {
            all.push((at + 8, at + size));
        }
        at += size;
    }
    all
}

fn samples(b: &[u8]) -> HashMap<String, Vec<(usize, usize)>> {
    let inside = |r, path: &[&str]| path.iter().fold(r, |r, k| find(b, r, k)[0]);
    let moov = find(b, (0, b.len()), "moov")[0];
    assert!(find(b, moov, "mvex").is_empty());
    let mut all = HashMap::new();
    for trak in find(b, moov, "trak") {
        let kind = inside(trak, &["mdia", "hdlr"]).0 + 8;
        let stbl = inside(trak, &["mdia", "minf", "stbl"]);
        let (sizes, places, runs) = (inside(stbl, &["stsz"]).0, inside(stbl, &["stco"]).0, inside(stbl, &["stsc"]).0);
        let mut found = Vec::new();
        for i in 0..int(b, places + 4) {
            let mut at = int(b, places + 8 + i * 4);
            let run = (0..int(b, runs + 4)).rev().find(|n| int(b, runs + 8 + n * 12) <= i + 1).unwrap();
            for _ in 0..int(b, runs + 12 + run * 12) {
                let size = int(b, sizes + 12 + found.len() * 4);
                found.push((at, size));
                at += size;
            }
        }
        assert_eq!(found.len(), int(b, sizes + 8));
        all.insert(String::from_utf8_lossy(&b[kind..kind + 4]).into_owned(), found);
    }
    all
}

#[test]
fn what_the_tv_refuses_does_not_disconnect_it() {
    let b = Bench::new(false, false, &[]);
    b.cast.load(b.episode("bad"), 0, true);
    b.wait("tell", 25, |r| !b.events().is_empty() && r.connected);
    assert_eq!(b.events(), [Event::Trouble { message: "not_played".into() }]);
    b.watch("ep1", 0);
}

#[test]
fn only_the_button_disconnects() {
    let b = Bench::new(false, false, &[]);
    b.watch("ep1", 0);
    for id in ["ep2", "other1", "gone", "ep3", "other2"] {
        b.cast.load(b.episode(id), 0, true);
        b.pass(120);
    }
    b.wait("keep only the last", 15, |r| on(r, "other2"));
    assert_eq!(b.tv.screen.lock().unwrap().title, "Series & <other2>");
    b.cast.load(b.episode("gone"), 0, true);
    b.wait("tell that it is off the air", 10, |r| !b.events().is_empty() && r.connected && !r.loading);
    b.watch("ep3", 30_000);
    b.tv.off.store(true, Ordering::Release);
    b.pass(8_000);
    assert!(b.look().loading);
    b.tv.off.store(false, Ordering::Release);
    b.wait("come back by itself", 10, |r| on(r, "ep3"));
    let address = b.tv.screen.lock().unwrap().address.clone();
    assert_eq!(lan::send("GET", &address.replace(".mp4", "x.mp4"), &[], "", None).unwrap().status, 404);
    b.cast.disconnect();
    b.wait("stop the TV", 10, |_| b.tv.state() == "STOPPED");
    std::thread::sleep(Duration::from_millis(200));
    assert!(lan::send("HEAD", &address, &[], "", None).is_err(), "the video left the network");
}

fn stays(queue: bool) {
    let b = Bench::new(true, queue, &["ep1", "ep2", "ep3"]);
    b.watch("ep1", 0);
    for next in ["ep2", "ep3"] {
        b.pass(2_000);
        b.tv.jump(LENGTH_MS - 6_000);
        b.wait(next, 20, |r| on(r, next));
        assert_eq!(b.tv.screen.lock().unwrap().title, format!("Series & <{next}>"));
    }
    b.pass(2_000);
    b.tv.jump(LENGTH_MS - 6_000);
    b.wait("end the last", 20, |_| b.events().len() == 3);
    b.pass(3_000);
    assert_eq!(b.events(), [ended("ep1"), ended("ep2"), ended("ep3")]);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0), "the TV left the video");
    assert_eq!(b.tv.state(), "PAUSED_PLAYBACK", "waits on the last picture");
}

#[test]
fn a_samsung_stays_on_the_video_with_a_queue() {
    stays(true);
}

#[test]
fn a_samsung_stays_on_the_video_without_a_queue() {
    stays(false);
}

#[test]
fn a_samsung_waits_for_a_slow_provider() {
    let b = Bench::new(true, false, &["ep1", "ep2"]);
    b.site.slow_ms.store(4_000, Ordering::Release);
    b.watch("ep1", 0);
    b.pass(2_000);
    b.tv.jump(LENGTH_MS - 5_000);
    b.wait("wait on the picture", 10, |_| b.tv.state() == "PAUSED_PLAYBACK");
    b.wait("go on to episode 2", 20, |r| on(r, "ep2"));
    for other in ["other1", "other2"] {
        b.watch(other, 0);
        assert_eq!(b.tv.screen.lock().unwrap().title, format!("Series & <{other}>"));
    }
    b.cast.load(b.episode("gone"), 0, true);
    b.wait("give up", 10, |r| r.video_id == "gone" && !r.loading);
    assert_eq!(b.tv.state(), "PAUSED_PLAYBACK");
    b.cast.load(b.episode("ep1"), 0, false);
    b.pass(1_500);
    assert_eq!(b.tv.exits(), 0, "the TV left the video");
    b.cast.disconnect();
    b.wait("only the button closes", 10, |_| b.tv.exits() == 1);
}

#[test]
fn a_samsung_waits_for_the_internet() {
    let b = Bench::new(true, false, &[]);
    b.goes_down_after_the_first_part();
    b.watch("ep1", 0);
    b.pass(12_000);
    assert_eq!(b.tv.state(), "PLAYING");
    assert!(!b.tv.received(&b.site.video), "there was no outage");
    b.site.down.store(false, Ordering::Release);
    b.wait("receive the rest", 20, |_| b.tv.received(&b.site.video));
    assert_eq!((b.tv.exits(), b.tv.orders("Play")), (0, 1), "nothing was sent again");
}

#[test]
fn what_the_internet_closed_comes_back() {
    let b = Bench::new(true, false, &[]);
    b.goes_down_after_the_first_part();
    b.watch("ep1", 0);
    b.tv.jump(300_000);
    b.pass(3_000);
    b.tv.remote("STOPPED");
    b.pass(7_000);
    let r = b.look();
    assert!(r.playing && r.loading, "{r:?}");
    b.site.down.store(false, Ordering::Release);
    b.wait("come back by itself", 20, |r| on(r, "ep1"));
    b.wait("at the same place", 5, |_| (300_000..325_000).contains(&b.tv.position()));
    assert_eq!(b.events(), []);
}

/// One after the other, as whoever is choosing what to watch does.
const CHOICES: [&str; 7] = ["film1", "film2", "other1", "ep2", "channel1", "channel2", "film3"];

#[test]
fn the_picture_stays_until_the_next_one_comes() {
    let mut b = Bench::single(true, true, &["ep1", "ep2"]);
    b.resume.insert("film3", 90_000);
    b.tv.reopens.store(true, Ordering::Release);
    b.site.slow_ms.store(1_500, Ordering::Release);
    b.watch(CHOICES[0], 0);
    for id in &CHOICES[1..] {
        b.pass(1_500);
        let before = b.title();
        b.cast.load(b.episode(id), b.episode(id).resume_ms, true);
        b.pass(700);
        assert_eq!(b.title(), before, "the picture left before {id} was ready");
        assert!(matches!(b.tv.state(), "PLAYING" | "PAUSED_PLAYBACK"));
        b.wait(&format!("change to {id}"), 20, |r| on(r, id));
        assert_eq!((b.title(), b.tv.state()), (format!("Series & <{id}>"), "PLAYING"));
    }
    b.wait("go on from where it was", 5, |_| (90_000..110_000).contains(&b.tv.position()));
    assert_eq!((b.tv.exits(), b.tv.orders("SetAVTransportURI"), b.tv.orders("Stop")), (0, 1, 0), "the TV left the video");
    assert_eq!(b.events(), []);
}

#[test]
fn a_tv_deaf_to_next_still_changes() {
    let b = Bench::single(true, true, &[]);
    b.tv.deaf_to_next.store(true, Ordering::Release);
    b.watch("film1", 0);
    for id in ["film2", "channel1", "film3"] {
        b.pass(1_000);
        b.watch(id, 0);
        assert_eq!(b.title(), format!("Series & <{id}>"));
    }
    assert_eq!((b.tv.orders("Next"), b.tv.orders("SetAVTransportURI")), (1, 4), "asked only once");
    b.pass(3_000);
    assert_eq!((b.title(), b.events()), ("Series & <film3>".to_string(), vec![]));
}

#[test]
fn a_choice_in_the_middle_of_a_change_wins() {
    let b = Bench::single(true, true, &[]);
    b.watch("film1", 0);
    b.pass(1_000);
    for (id, wait) in [("film2", 300), ("film3", 600), ("channel1", 150), ("other1", 450), ("film4", 0)] {
        b.cast.load(b.episode(id), 0, true);
        b.pass(wait);
    }
    b.wait("the last choice", 20, |r| on(r, "film4") && b.title() == "Series & <film4>");
    b.pass(8_000);
    assert_eq!((b.title(), b.tv.state()), ("Series & <film4>".to_string(), "PLAYING"));
    assert_eq!(b.events(), []);
}

#[test]
fn a_video_given_up_while_opening_frees_the_account() {
    let b = Bench::single(true, true, &[]);
    b.watch("film1", 0);
    // Around the moment when the provider answers, whenever that is.
    for wait in (0..12).map(|i| i * 15) {
        b.cast.load(b.episode("film2"), 0, true);
        b.pass(wait);
        b.cast.load(b.episode("film3"), 0, true);
        b.wait("open the one chosen last", 6, |r| on(r, "film3"));
    }
    assert_eq!(b.events(), []);
}

#[test]
fn next_on_the_remote_skips_the_episode() {
    let mut b = Bench::new(true, true, &["ep1", "ep2", "ep3"]);
    b.resume.insert("ep2", 90_000);
    let queued = |b: &Bench| b.tv.screen.lock().unwrap().queued.is_some();
    b.watch("ep1", 0);
    b.tv.jump(300_000);
    b.wait("have the next in the queue", 40, |_| queued(&b));
    let address = b.tv.screen.lock().unwrap().address.clone();
    assert_eq!(lan::send("HEAD", &address, &[], "", None).unwrap().status, 200, "the one of now is still delivered");
    assert!(b.tv.press_next());
    b.wait("see the skip", 20, |r| on(r, "ep2"));
    let skipped = |from: &str, to: &str| Event::Moved { from: from.into(), to: to.into(), ended: false };
    assert_eq!(b.events(), [skipped("ep1", "ep2")]);
    b.wait("go to the place of episode 2", 5, |_| (90_000..110_000).contains(&b.tv.position()));
    b.pass(2_000);
    b.tv.jump(LENGTH_MS - 150_000); // the last minutes: its beginning comes to memory
    b.wait("have the following in the queue", 40, |_| queued(&b));
    b.pass(3_000);
    b.site.down.store(true, Ordering::Release);
    assert!(b.tv.press_next());
    b.wait("skip again", 20, |r| on(r, "ep3"));
    b.site.down.store(false, Ordering::Release);
    b.wait("receive the rest", 20, |_| b.tv.received(&b.site.video));
    assert_eq!(b.events(), [skipped("ep1", "ep2"), skipped("ep2", "ep3")]);
    assert_eq!(b.tv.exits(), 0);
}

fn back_to_the_series_of_now(keeps_queue: bool, stubborn: bool) {
    let b = Bench::new(true, true, &["a1", "a2"]);
    b.tv.keeps_queue.store(keeps_queue, Ordering::Release);
    b.tv.stubborn.store(stubborn, Ordering::Release);
    let title = |b: &Bench| b.tv.screen.lock().unwrap().title.clone();
    b.watch("a1", 0);
    b.tv.jump(300_000);
    b.wait("have a2 in the queue", 40, |_| b.tv.screen.lock().unwrap().queued.is_some());
    let old = {
        let s = b.tv.screen.lock().unwrap();
        [s.address.clone(), s.queued.clone().unwrap().0]
    };
    b.goes_down_after_the_first_part();
    b.watch("b1", 600_000);
    b.pass(3_000);
    if !b.tv.press_next() {
        b.tv.remote("STOPPED");
    }
    b.pass(2_000);
    b.site.down.store(false, Ordering::Release);
    b.wait("come back to b1", 25, |r| on(r, "b1") && title(&b) == "Series & <b1>" && b.tv.state() == "PLAYING");
    b.wait("at the same place", 5, |_| (600_000..625_000).contains(&b.tv.position()));
    assert_eq!(b.events(), [], "no episode of A ended or was skipped");
    for address in old {
        assert_eq!(lan::send("GET", &address, &[], "", None).unwrap().status, 404, "series A is still delivered");
    }
}

#[test]
fn an_outage_after_changing_series_returns_to_the_new_one() {
    back_to_the_series_of_now(false, false);
}

#[test]
fn a_tv_that_keeps_its_queue_does_not_go_back() {
    back_to_the_series_of_now(true, false);
}

#[test]
fn nor_does_one_that_never_empties_it() {
    back_to_the_series_of_now(true, true);
}

#[test]
fn nothing_is_left_of_many_changes() {
    let b = Bench::new(true, false, &[]);
    let mut held = Vec::new();
    for (n, id) in ["series1", "series2", "series3", "series4", "series5", "series6"].into_iter().enumerate() {
        b.watch(id, (n as i64 + 1) * 60_000);
        assert_eq!(b.tv.screen.lock().unwrap().title, format!("Series & <{id}>"));
        let url = url::Url::parse(&b.tv.screen.lock().unwrap().address).unwrap();
        for _ in 0..5 {
            let mut socket = TcpStream::connect((url.host_str().unwrap(), url.port().unwrap())).unwrap();
            socket.write_all(format!("GET {} HTTP/1.1\r\nHost: tv\r\n\r\n", url.path()).as_bytes()).unwrap();
            held.push(socket);
        }
        b.pass(300);
    }
    assert_eq!(b.tv.exits(), 0);
}

#[test]
fn a_tv_that_loses_the_order_still_resumes() {
    let b = Bench::new(true, false, &[]);
    b.tv.lost_seeks.store(2, Ordering::Release);
    b.watch("ep1", 600_000);
    b.wait("go to the place", 15, |_| (600_000..620_000).contains(&b.tv.position()));
    b.pass(4_000);
    assert_eq!(b.tv.orders("Seek"), 3, "does not ask again without need");
    assert!((600_000..630_000).contains(&b.look().position_ms));
}

#[test]
fn an_outage_between_two_answers_keeps_the_place() {
    let b = Bench::new(true, false, &[]);
    b.goes_down_after_the_first_part();
    b.watch("ep1", 600_000);
    b.pass(3_000);
    b.tv.closes_between.store(true, Ordering::Release);
    b.pass(4_000);
    b.site.down.store(false, Ordering::Release);
    b.wait("come back at the same place", 25, |r| on(r, "ep1") && (598_000..630_000).contains(&b.tv.position()));
}

#[test]
fn next_previous_and_the_end_never_leave_the_video() {
    let b = Bench::new(true, true, &["ep1", "ep2", "ep3"]);
    for id in ["ep1", "ep2", "ep3", "ep2", "ep1"] {
        b.watch(id, 0);
        assert_eq!(b.tv.screen.lock().unwrap().title, format!("Series & <{id}>"));
    }
    b.pass(2_000);
    b.tv.jump(LENGTH_MS - 6_000);
    b.wait("end and go on to episode 2", 20, |r| on(r, "ep2"));
    b.watch("b1", 0);
    b.wait("receive the whole video", 20, |_| b.tv.received(&b.site.video));
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0), "the TV left the video");
}

/// The provider only answers a skip once the previous request is closed, and the TV leaves it open.
#[test]
fn a_skip_does_not_wait_for_the_rest_of_the_video() {
    let b = Bench::new(true, true, &[]);
    b.site.in_line.store(true, Ordering::Release);
    b.watch("ep1", 0);
    let address = url::Url::parse(&b.tv.screen.lock().unwrap().address).unwrap();
    let mut old = TcpStream::connect((address.host_str().unwrap(), address.port().unwrap())).unwrap();
    old.write_all(format!("GET {} HTTP/1.1\r\nHost: tv\r\nRange: bytes=0-\r\n\r\n", address.path()).as_bytes()).unwrap();
    b.pass(1_000);
    for minutes in [12, 3, 20] {
        let asked = Instant::now();
        b.tv.remote_seek(minutes * 60_000, &b.site.video);
        assert!(asked.elapsed() < Duration::from_secs(4), "{:?}", asked.elapsed());
    }
    assert_eq!(b.tv.exits(), 0);
}

/// Everything the remote does, with an account that allows a single connection.
#[test]
fn the_remote_does_everything_with_a_single_connection() {
    let b = Bench::single(true, true, &["ep1", "ep2", "ep3"]);
    b.watch("ep1", 0);
    for minutes in [10, 3, 20, 1, 15] {
        b.tv.remote_seek(minutes * 60_000, &b.site.video);
        b.wait("follow the remote", 5, |r| on(r, "ep1") && (r.position_ms - b.tv.position()).abs() < 3_000);
    }
    for (from, to) in [("ep1", "ep2"), ("ep2", "ep3")] {
        b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
        assert!(b.tv.press_next());
        b.wait("skip", 15, |r| on(r, to) && b.tv.state() == "PLAYING");
        assert_eq!(b.title(), format!("Series & <{to}>"));
        assert_eq!(b.events().last(), Some(&Event::Moved { from: from.into(), to: to.into(), ended: false }));
    }
    // Back to the start twice, as the "previous" button of a TV does.
    b.pass(3_000);
    b.tv.jump(300_000);
    b.pass(3_000);
    b.tv.jump(0);
    b.pass(4_000);
    b.tv.jump(0);
    b.wait("ask for the previous", 6, |_| b.events().last() == Some(&Event::WantsPrevious { id: "ep3".into() }));
    b.watch("ep2", 0);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0));
}

/// Going back to the start once is only that.
#[test]
fn one_return_to_the_start_is_not_previous() {
    let b = Bench::new(true, true, &[]);
    b.watch("ep1", 0);
    b.tv.jump(300_000);
    b.pass(3_000);
    b.tv.jump(0);
    b.pass(5_000);
    assert_eq!(b.events(), []);
}

#[test]
fn channels_change_without_leaving_the_video() {
    let b = Bench::single(true, true, &["channel1", "channel2", "list3"]);
    b.watch("channel1", 0);
    b.sees("the first", 200);
    // By the app, by the remote, and to a channel that is a playlist.
    b.watch("channel2", 0);
    b.sees("the second", 200);
    assert!(b.tv.screen.lock().unwrap().packets.iter().all(|c| *c == b'2'), "the picture of another channel");
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    assert!(b.tv.press_next());
    b.wait("skip", 15, |r| on(r, "list3") && r.live);
    b.sees("the third", 500);
    assert!(b.tv.screen.lock().unwrap().packets.iter().all(|c| *c == b'3'), "the picture of another channel");
    for id in ["channel1", "ep1", "channel2"] {
        b.watch(id, 0);
    }
    b.sees("the last", 200);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0));
}

#[test]
fn a_channel_that_drops_stays_on_the_tv() {
    let b = Bench::single(true, false, &[]);
    b.watch("channel1", 0);
    b.sees("the picture", 200);
    for _ in 0..3 {
        b.site.cut_live.fetch_add(1, Ordering::AcqRel);
        b.sees("the picture again", 200);
    }
    b.site.down.store(true, Ordering::Release);
    b.pass(12_000);
    assert_eq!(b.tv.state(), "PLAYING", "the TV gave up");
    b.site.down.store(false, Ordering::Release);
    b.sees("the picture after the outage", 200);
    // It accepts the connection and sends nothing.
    b.site.mute.store(true, Ordering::Release);
    b.pass(12_000);
    b.site.mute.store(false, Ordering::Release);
    b.sees("the picture after the silence", 200);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop"), b.tv.orders("Play")), (0, 0, 1), "nothing was sent again");
    b.cast.set_playing(false);
    b.wait("pause", 5, |r| !r.playing && b.tv.state() == "PAUSED_PLAYBACK");
    b.wait("free the account", 5, |_| b.site.open.load(Ordering::Acquire) == 0);
    b.cast.set_playing(true);
    b.wait("tune again", 15, |r| on(r, "channel1"));
    b.sees("the picture after the pause", 200);
    assert_eq!(b.tv.exits(), 0);
}

/// The TV still says that it is playing, but the request it waits for is gone.
#[test]
fn the_wifi_goes_away_and_the_tv_does_not_notice() {
    let b = Bench::single(true, true, &["channel1", "channel2"]);
    for (id, from, away) in [("channel1", 0, 3_000), ("b1", 600_000, 12_000), ("channel1", 0, 25_000)] {
        b.watch(id, from);
        b.pass(6_000);
        b.site.down.store(true, Ordering::Release);
        b.tv.lose_wifi();
        b.pass(away);
        b.tv.off.store(false, Ordering::Release);
        b.site.down.store(false, Ordering::Release);
        b.wait("come back", 25, |r| on(r, id) && !b.tv.screen.lock().unwrap().frozen && b.tv.state() == "PLAYING");
        assert_eq!(b.title(), format!("Series & <{id}>"));
        if from > 0 {
            assert!((598_000..625_000).contains(&b.tv.position()), "{}", b.tv.position());
        }
    }
    assert_eq!((b.tv.exits(), b.events()), (0, vec![]));
}

/// The Wi-Fi goes away while the TV opens the next video, or one chosen on the phone.
#[test]
fn the_wifi_goes_away_while_the_tv_opens_a_video() {
    let b = Bench::single(true, true, &["film1", "film2"]);
    for by_remote in [true, false] {
        b.watch("film1", 0);
        b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
        b.site.slow_ms.store(3_000, Ordering::Release);
        if by_remote {
            assert!(b.tv.press_next());
            b.wait("notice", 5, |r| r.video_id == "film2");
        } else {
            b.cast.load(b.episode("film2"), 0, true);
            b.wait("begin to open", 10, |_| b.title() == "Series & <film2>" && b.tv.state() == "TRANSITIONING");
        }
        b.tv.lose_wifi();
        b.pass(4_000);
        b.site.slow_ms.store(0, Ordering::Release);
        b.tv.off.store(false, Ordering::Release);
        b.wait("come back to the new one", 14, |r| on(r, "film2") && b.tv.state() == "PLAYING");
        assert_eq!(b.title(), "Series & <film2>");
    }
    assert_eq!(b.tv.exits(), 0);
}

/// Soon after an outage, "next" on the remote is still an order of the person.
#[test]
fn next_on_the_remote_counts_after_an_outage() {
    let b = Bench::single(true, true, &["film1", "film2", "film3"]);
    b.watch("film1", 0);
    for next in ["film2", "film3"] {
        if next == "film2" {
            b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
        }
        b.tv.off.store(true, Ordering::Release);
        b.pass(3_000);
        b.tv.off.store(false, Ordering::Release);
        b.pass(5_000);
        b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
        assert!(b.tv.press_next());
        b.wait("skip", 15, |r| on(r, next) && b.tv.state() == "PLAYING");
        b.pass(4_000);
        assert_eq!(b.title(), format!("Series & <{next}>"));
    }
    assert_eq!((b.tv.exits(), b.tv.orders("SetAVTransportURI")), (0, 1), "nothing was sent again");
}

/// A, then B over it, then an outage in which the TV gives up: B comes back, whatever A and B are.
#[test]
fn an_outage_always_returns_to_what_was_on() {
    let b = Bench::single(true, true, &["ep1", "ep2"]);
    for (old, new) in [("ep1", "channel1"), ("channel2", "b1"), ("channel1", "list2"), ("ep1", "b2")] {
        b.site.down.store(false, Ordering::Release);
        b.watch(old, 0);
        b.pass(4_000);
        let from = if new.starts_with('b') { 600_000 } else { 0 };
        b.watch(new, from);
        b.pass(3_000);
        b.site.down.store(true, Ordering::Release);
        // What the phone holds would be enough for a file this small.
        if from > 0 {
            b.tv.remote("STOPPED");
            continue_down(&b);
            assert!(!on(&b.look(), old));
            b.site.down.store(false, Ordering::Release);
            b.pass(1_000);
            if !b.look().playing {
                b.cast.set_playing(true);
            }
        } else {
            b.pass(2_000);
            b.tv.remote("STOPPED");
            continue_down(&b);
            b.site.down.store(false, Ordering::Release);
        }
        b.wait("come back", 25, |r| on(r, new) && b.tv.state() == "PLAYING");
        assert_eq!(b.title(), format!("Series & <{new}>"));
        if from > 0 {
            b.wait("the same place", 5, |_| (595_000..640_000).contains(&b.tv.position()));
        }
    }
    assert_eq!(b.events(), []);
}

fn continue_down(b: &Bench) {
    b.pass(4_000);
}

/// Only episodes go on by themselves. The remote's "next" still works on a film.
#[test]
fn a_film_ends_without_going_to_another() {
    let b = Bench::single(true, true, &["film1", "film2", "film3"]);
    b.watch("film1", 0);
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    assert!(b.tv.press_next());
    b.wait("skip", 15, |r| on(r, "film2") && b.tv.state() == "PLAYING");
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    b.tv.jump(LENGTH_MS - 12_000);
    b.wait("empty the queue", 6, |_| b.tv.screen.lock().unwrap().queued.is_none());
    b.wait("end", 20, |_| b.events().last() == Some(&Event::Ended { id: "film2".into() }));
    b.pass(3_000);
    assert_eq!(b.title(), "Series & <film2>");
    assert_eq!((b.tv.state(), b.tv.exits()), ("PAUSED_PLAYBACK", 0));
}

/// The TV goes to the queue before anyone can stop it.
#[test]
fn a_film_that_ends_at_once_does_not_start_another() {
    let b = Bench::single(true, true, &["film1", "film2"]);
    b.watch("film1", 0);
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    b.tv.jump(LENGTH_MS - 5_000);
    b.pass(1_200);
    b.tv.jump(LENGTH_MS);
    b.wait("end", 10, |_| b.events().last() == Some(&Event::Ended { id: "film1".into() }));
    b.pass(3_000);
    let r = b.look();
    assert_eq!((r.video_id.as_str(), r.playing, r.connected), ("film1", false, true));
    assert_ne!(b.tv.state(), "PLAYING");
}

/// A channel that goes off the air for good does not turn into the next one.
#[test]
fn a_channel_never_becomes_another_by_itself() {
    let b = Bench::single(true, true, &["channel1", "channel2"]);
    b.watch("channel1", 0);
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    b.site.down.store(true, Ordering::Release);
    b.pass(24_000);
    assert_eq!(b.look().video_id, "channel1");
    b.site.down.store(false, Ordering::Release);
    b.wait("come back", 30, |r| on(r, "channel1") && b.tv.state() == "PLAYING");
    b.sees("the same channel", 200);
    assert!(b.tv.screen.lock().unwrap().packets.iter().all(|c| *c == b'1'), "another channel");
    assert!(!b.events().iter().any(|e| matches!(e, Event::Moved { .. })), "{:?}", b.events());
}

/// Some TVs leave old requests open while they send new ones, and an outage may come right then.
#[test]
fn several_requests_of_one_film_all_survive_an_outage() {
    let b = Bench::single(true, true, &[]);
    b.watch("b1", 0);
    let address = url::Url::parse(&b.tv.screen.lock().unwrap().address).unwrap();
    let ask = |from: usize| {
        let address = address.clone();
        std::thread::spawn(move || {
            let mut socket = TcpStream::connect((address.host_str().unwrap(), address.port().unwrap())).unwrap();
            let range = format!("GET {} HTTP/1.1\r\nHost: tv\r\nRange: bytes={from}-{}\r\n\r\n", address.path(), from + 299_999);
            socket.write_all(range.as_bytes()).unwrap();
            let mut input = BufReader::new(socket);
            assert!(lan::line(&mut input).unwrap().contains(" 206 "));
            lan::headers_of(&mut input).unwrap();
            input.read_exact(&mut vec![0; 300_000])
        })
    };
    b.site.down.store(true, Ordering::Release);
    let asked: Vec<_> = [1_000_000, 1_500_000, 2_000_000].map(ask).into();
    b.pass(4_000);
    b.site.down.store(false, Ordering::Release);
    for one in asked {
        one.join().unwrap().expect("a request was cut");
    }
}

/// A person going through the list as fast as the buttons allow, with everything going wrong meanwhile.
fn restless_evening(seed: u32) {
    let b = Bench::single(true, true, &["ep1", "ep2", "ep3"]);
    let ids = ["ep1", "channel1", "ep2", "list2", "b1", "channel3", "ep3", "hls"];
    let mut dice = seed;
    for round in 0..40 {
        dice = dice.wrapping_mul(1_103_515_245).wrapping_add(12_345);
        let roll = dice >> 16;
        match roll % 8 {
            0 => b.cast.seek((roll as i64 % 20) * 60_000),
            1 => b.cast.set_playing(false),
            2 => b.cast.set_playing(true),
            3 => {
                let down = b.site.down.clone();
                down.store(true, Ordering::Release);
                std::thread::spawn(move || {
                    std::thread::sleep(Duration::from_millis(1_500));
                    down.store(false, Ordering::Release);
                });
            }
            4 => {
                b.site.cut_live.fetch_add(1, Ordering::AcqRel);
            }
            5 => {
                b.tv.press_next();
            }
            _ => b.cast.load(b.episode(ids[(roll as usize / 8 + round) % ids.len()]), 0, true),
        }
        b.pass(100 + (roll % 900) as u64);
        assert!(b.look().connected);
    }
    b.pass(2_000);
    b.site.down.store(false, Ordering::Release);
    for id in ["channel2", "ep2", "ep3"] {
        b.watch(id, 0);
        assert_eq!(b.title(), format!("Series & <{id}>"));
    }
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0), "the TV left the video: {:?}", b.tv.screen.lock().unwrap().orders);
    b.cast.disconnect();
    b.wait("the button ends it", 10, |_| b.tv.state() == "STOPPED");
    b.pass(500);
    assert_eq!(b.site.open.load(Ordering::Acquire), 0, "the account is still in use");
}

/// Orders on top of each other, as from someone who does not wait for the TV: only the last choice counts.
#[test]
fn orders_on_top_of_each_other_end_in_the_last_choice() {
    let b = Bench::single(true, true, &["ep1", "ep2", "ep3"]);
    b.watch("ep1", 0);
    for round in 0..12 {
        for id in ["ep2", "channel1", "ep3", "list2", "ep1"] {
            b.cast.load(b.episode(id), 0, true);
            b.cast.set_playing(round % 2 == 0);
            b.cast.seek(round * 60_000);
            b.cast.set_volume((round * 8) as i32);
            b.pass(5);
        }
    }
    b.cast.load(b.episode("channel2"), 0, true);
    b.wait("the last choice", 15, |r| on(r, "channel2"));
    b.sees("its picture", 200);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0), "the TV left the video");
    b.cast.disconnect();
    b.wait("the button ends it", 10, |_| b.tv.state() == "STOPPED");
    b.pass(500);
    assert_eq!(b.site.open.load(Ordering::Acquire), 0, "the account is still in use");
}

/// Changing with the internet down: it is what was chosen last that comes, once it is back.
#[test]
fn what_was_chosen_during_an_outage_plays_after_it() {
    let b = Bench::single(true, true, &["ep1", "ep2"]);
    b.watch("ep1", 0);
    b.site.down.store(true, Ordering::Release);
    b.cast.load(b.episode("ep2"), 0, true);
    b.pass(1_000);
    b.cast.load(b.episode("channel1"), 0, true);
    b.pass(9_000);
    assert!(b.look().loading);
    b.site.down.store(false, Ordering::Release);
    b.wait("the last choice", 20, |r| on(r, "channel1"));
    b.sees("its picture", 200);
    assert_eq!((b.events(), b.tv.exits()), (vec![], 0));
}

#[test]
fn a_restless_evening() {
    restless_evening(7);
}

#[test]
fn another_restless_evening() {
    restless_evening(2_026);
}

#[test]
fn one_more_restless_evening() {
    restless_evening(99);
}

/// The one after the current does not exist: the TV waits for another choice.
#[test]
fn next_to_nothing_keeps_the_tv() {
    let b = Bench::single(true, true, &["ep1", "gone"]);
    b.watch("ep1", 0);
    b.wait("have the next in the queue", 15, |_| b.tv.screen.lock().unwrap().queued.is_some());
    assert!(b.tv.press_next());
    b.wait("tell", 15, |_| b.events().last() == Some(&Event::Trouble { message: "unavailable".into() }));
    b.watch("ep2", 0);
    assert_eq!((b.tv.exits(), b.tv.orders("Stop")), (0, 0));
}
