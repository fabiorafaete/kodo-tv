//! Hands the video to the TV, only while there is one on it. The address has a secret that changes with
//! each video, so nothing else on the network can ask for it.

use std::io::{self, BufReader, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use super::dlna::{FEATURES, LIVE_FEATURES};
use super::lan::{self, fail};

pub trait TvFile: Send + Sync {
    fn size(&self) -> u64;
    fn mime(&self) -> &str {
        "video/mp4"
    }
    fn duration_ms(&self) -> i64 {
        0
    }
    /// A broadcast: no size, no end.
    fn is_live(&self) -> bool {
        false
    }
    /// Lets go of the provider at once. The TV's requests stay open until they are cut.
    fn halt(&self) {}
    /// Closes what was opened ahead of time.
    fn cool(&self) {}
    /// Reads the beginning ahead of time.
    fn warm(self: Arc<Self>) {}
    /// The TV is on it: the provider may be asked.
    fn allow(&self) {}
    /// Whether the provider already answered.
    fn is_open(&self) -> bool {
        true
    }
    /// The provider does not have it.
    fn is_missing(&self) -> bool {
        false
    }
    /// Waits until it can be delivered.
    fn wait_open(&self, _cut: &AtomicBool) -> io::Result<()> {
        Ok(())
    }
    fn delivered(&self) -> bool {
        false
    }
    /// The provider failed a moment ago.
    fn starved(&self) -> bool {
        false
    }
    fn failed_after(&self, _moment: Instant) -> bool {
        false
    }
    /// A channel that ended by itself, and not because the TV went elsewhere.
    fn went_off(&self) -> bool {
        false
    }
    /// The provider is failing right now.
    fn dry(&self) -> bool {
        false
    }
    /// The TV has a request open.
    fn is_asked(&self) -> bool {
        true
    }
    /// The TV is getting the video, or already has all that it asked for.
    fn is_fed(&self) -> bool {
        false
    }
    /// Everything already came, so the account is free.
    fn finished(&self) -> bool {
        false
    }
    fn write(&self, from: u64, to: u64, out: &mut dyn Write) -> io::Result<()>;
}

const MAX_CLIENTS: usize = 16;

type Shown = Option<(String, Arc<dyn TvFile>)>;

#[derive(Default)]
struct Shelf {
    published: Shown,
    waiting: Shown,
    leaving: Shown,
}

struct Client {
    number: usize,
    socket: TcpStream,
    path: String,
    cut: Arc<AtomicBool>,
}

impl Client {
    fn cut(&self) {
        self.cut.store(true, Ordering::Release);
        let _ = self.socket.shutdown(std::net::Shutdown::Both);
    }
}

struct Sending<'a> {
    socket: &'a TcpStream,
    cut: &'a AtomicBool,
}

impl Write for Sending<'_> {
    fn write(&mut self, b: &[u8]) -> io::Result<usize> {
        loop {
            if self.cut.load(Ordering::Acquire) {
                return Err(fail("not wanted any more"));
            }
            match self.socket.write(b) {
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => std::thread::sleep(Duration::from_millis(2)),
                other => return other,
            }
        }
    }
    /// Nothing is held back; this only tells whether the TV is still wanted here.
    fn flush(&mut self) -> io::Result<()> {
        if self.cut.load(Ordering::Acquire) { Err(fail("not wanted any more")) } else { Ok(()) }
    }
}

struct Shared {
    shelf: RwLock<Shelf>,
    open: Mutex<Vec<Client>>,
    closed: AtomicBool,
    asked: AtomicUsize,
}

pub struct TvServer {
    port: u16,
    shared: Arc<Shared>,
}

impl TvServer {
    pub fn start() -> io::Result<TvServer> {
        let listener = TcpListener::bind((Ipv4Addr::UNSPECIFIED, 0))?;
        let port = listener.local_addr()?.port();
        let shared = Arc::new(Shared {
            shelf: RwLock::default(),
            open: Mutex::default(),
            closed: AtomicBool::new(false),
            asked: AtomicUsize::new(0),
        });
        let all = shared.clone();
        std::thread::spawn(move || {
            let mut number = 0;
            for client in listener.incoming() {
                if all.closed.load(Ordering::Acquire) {
                    return;
                }
                let Ok(client) = client else {
                    std::thread::sleep(Duration::from_millis(200));
                    continue;
                };
                number += 1;
                let cut = Arc::new(AtomicBool::new(false));
                {
                    let mut open = all.open.lock().unwrap_or_else(|e| e.into_inner());
                    let known = client.peer_addr().is_ok_and(|a| lan::is_at_home(a.ip()));
                    let (true, Ok(copy)) = (known && open.len() < MAX_CLIENTS, client.try_clone()) else { continue };
                    open.push(Client { number, socket: copy, path: String::new(), cut: cut.clone() });
                }
                let all = all.clone();
                std::thread::spawn(move || {
                    let _ = answer(&client, number, &cut, &all);
                    all.open.lock().unwrap_or_else(|e| e.into_inner()).retain(|c| c.number != number);
                });
            }
        });
        Ok(TvServer { port, shared })
    }

    pub fn publish(&self, file: Arc<dyn TvFile>, me: IpAddr, next: bool) -> String {
        let secret: String = super::secret().iter().map(|b| format!("{b:02x}")).collect();
        let path = format!("/{secret}.{}", extension(file.mime()));
        let address = format!("http://{me}:{}{path}", self.port);
        let mut shelf = self.shared.shelf.write().unwrap_or_else(|e| e.into_inner());
        if next {
            shelf.waiting = Some((path, file));
        } else {
            shelf.leaving = shelf.published.replace((path, file));
            shelf.waiting = None;
        }
        address
    }

    pub fn advance(&self, address: &str) -> bool {
        let mut shelf = self.shared.shelf.write().unwrap_or_else(|e| e.into_inner());
        if !shelf.waiting.as_ref().is_some_and(|(path, _)| address.ends_with(path.as_str())) {
            return false;
        }
        shelf.leaving = shelf.published.take();
        shelf.published = shelf.waiting.take();
        true
    }

    pub fn settle(&self) {
        if let Some((_, file)) = self.shared.shelf.write().unwrap_or_else(|e| e.into_inner()).leaving.take() {
            file.halt();
        }
        self.cut_forgotten();
    }

    /// Closes the TV's requests for videos no longer here. Changing videos quickly would otherwise pile
    /// them up until there is no room for the last one chosen.
    pub fn cut_forgotten(&self) {
        let known: Vec<String> = {
            let shelf = self.shared.shelf.read().unwrap_or_else(|e| e.into_inner());
            [&shelf.published, &shelf.waiting, &shelf.leaving].into_iter().flatten().map(|(p, _)| p.clone()).collect()
        };
        for c in self.shared.open.lock().unwrap_or_else(|e| e.into_inner()).iter() {
            if !c.path.is_empty() && !known.contains(&c.path) {
                c.cut();
            }
        }
    }

    /// Frees the provider's connection for the next video, while the TV still holds this one.
    pub fn halt(&self) {
        let shelf = self.shared.shelf.read().unwrap_or_else(|e| e.into_inner());
        for (_, file) in [&shelf.published, &shelf.leaving].into_iter().flatten() {
            file.halt();
        }
    }

    pub fn starved(&self) -> bool {
        let shelf = self.shared.shelf.read().unwrap_or_else(|e| e.into_inner());
        shelf.published.as_ref().is_some_and(|(_, file)| file.starved())
    }

    pub fn was_asked(&self) -> bool {
        self.asked() > 0
    }

    /// How many times the TV asked for a video.
    pub fn asked(&self) -> usize {
        self.shared.asked.load(Ordering::Acquire)
    }

    pub fn close(&self) {
        if self.shared.closed.swap(true, Ordering::AcqRel) {
            return;
        }
        let shelf = std::mem::take(&mut *self.shared.shelf.write().unwrap_or_else(|e| e.into_inner()));
        for (_, file) in [shelf.published, shelf.waiting, shelf.leaving].into_iter().flatten() {
            file.halt();
        }
        for c in self.shared.open.lock().unwrap_or_else(|e| e.into_inner()).iter() {
            c.cut();
        }
        let _ = TcpStream::connect_timeout(&SocketAddr::from((Ipv4Addr::LOCALHOST, self.port)), Duration::from_millis(500));
    }
}

impl Drop for TvServer {
    fn drop(&mut self) {
        self.close();
    }
}

fn extension(mime: &str) -> &'static str {
    match mime {
        m if m.contains("matroska") || m.contains("mkv") => "mkv",
        m if m.contains("mp2t") || m.contains("mpeg-tts") => "ts",
        m if m.contains("msvideo") || m.contains("avi") => "avi",
        m if m.contains("flv") => "flv",
        m if m.contains("mpeg") || m.contains("mp2p") => "mpg",
        _ => "mp4",
    }
}

fn answer(client: &TcpStream, number: usize, cut: &AtomicBool, shared: &Shared) -> io::Result<()> {
    client.set_read_timeout(Some(Duration::from_secs(15)))?;
    let _ = client.set_nodelay(true);
    let mut input = BufReader::new(client);
    let mut out = client;
    let first = lan::line(&mut input)?;
    let mut words = first.split(' ');
    let (method, path) = (words.next().unwrap_or(""), words.next().unwrap_or(""));
    let headers = lan::headers_of(&mut input)?;
    if let Some(c) = shared.open.lock().unwrap_or_else(|e| e.into_inner()).iter_mut().find(|c| c.number == number) {
        c.path = path.into();
    }
    let file = {
        let shelf = shared.shelf.read().unwrap_or_else(|e| e.into_inner());
        let found = [&shelf.published, &shelf.waiting, &shelf.leaving].into_iter().flatten().find(|(p, _)| p == path).map(|(_, f)| f.clone());
        found
    };
    let Some(file) = file.filter(|_| matches!(method, "GET" | "HEAD")) else {
        return out.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    };
    shared.asked.fetch_add(1, Ordering::AcqRel);
    if method == "HEAD" && !file.is_open() {
        // Only a check of what is in the queue.
        let head = format!("HTTP/1.1 200 OK\r\nContent-Type: {}\r\nConnection: close\r\n\r\n", file.mime());
        return out.write_all(head.as_bytes());
    }
    file.wait_open(cut)?;
    if file.is_live() {
        let head = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {}\r\ntransferMode.dlna.org: Streaming\r\n\
             contentFeatures.dlna.org: {LIVE_FEATURES}\r\nConnection: close\r\n\r\n",
            file.mime()
        );
        out.write_all(head.as_bytes())?;
        if method == "GET" {
            client.set_nonblocking(true)?;
            file.write(0, 0, &mut Sending { socket: client, cut })?;
        }
        return Ok(());
    }
    let size = file.size();
    let asked = headers.iter().find(|(k, _)| k == "range").map(|(_, v)| v.as_str());
    let Some((from, to)) = range(asked, size) else {
        let no = format!("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        return out.write_all(no.as_bytes());
    };
    let mut head = String::from(if asked.is_some() { "HTTP/1.1 206 Partial Content\r\n" } else { "HTTP/1.1 200 OK\r\n" });
    head.push_str(&format!("Content-Type: {}\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\n", file.mime(), to - from));
    if asked.is_some() {
        head.push_str(&format!("Content-Range: bytes {from}-{}/{size}\r\n", to - 1));
    }
    head.push_str(&format!("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: {FEATURES}\r\nConnection: close\r\n\r\n"));
    out.write_all(head.as_bytes())?;
    if method == "GET" {
        client.set_nonblocking(true)?;
        file.write(from, to, &mut Sending { socket: client, cut })?;
        client.set_nonblocking(false)?;
    }
    out.flush()
}

pub fn range(header: Option<&str>, size: u64) -> Option<(u64, u64)> {
    let all = Some((0, size));
    let Some(spec) = header.and_then(|h| h.trim().strip_prefix("bytes=")) else { return all };
    let Some((first, last)) = spec.split_once('-') else { return all };
    if !first.bytes().chain(last.bytes()).all(|b| b.is_ascii_digit()) {
        return all;
    }
    let (from, to) = match (first.parse::<u64>().ok(), last.parse::<u64>().ok()) {
        (Some(from), last) => (from, last.map_or(size, |l| l.saturating_add(1).min(size))),
        (None, Some(end)) => (size.saturating_sub(end), size),
        (None, None) => return None,
    };
    (from < to).then_some((from, to))
}

/// Some TVs only read the index, which may be at the end of the file: that is not having watched it.
pub fn watched(from: u64, to: u64, size: u64) -> bool {
    to >= size && to - from >= size / 30
}
