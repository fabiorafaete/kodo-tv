//! What any TV plays: a plain file with a size, or a broadcast that never ends, however the provider
//! has it.
//!
//! TVs play files, and many providers only have a list of pieces (HLS). Here the pieces become a single
//! file, so that the TV can also pause and go to another moment. Nothing is converted or stored: MPEG-TS
//! pieces already are a file once joined, and of MP4 only the index is written again.

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{self, Write};
use std::pin::pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, Weak};
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::{StreamExt, TryStreamExt};
use once_cell::sync::Lazy;
use reqwest::header::{HeaderMap, HeaderName, HeaderValue, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, RANGE, USER_AGENT};
use reqwest::{Client, Response, StatusCode};

use super::cast::Video;
use super::feed::{silence, Core, Feed, Next, Packets};
use super::lan::fail;
use super::mp4;
use super::server::{watched, TvFile};
use super::NET;
use crate::addresses::{self, ADDRESSES};
use crate::http_client::{build_http_client, send_again_if_lost};
use crate::parser::resolve_url;
use crate::steady::{Timeline, STALLED};

/// Providers refuse for a moment while the previous video still counts as open.
const OPEN_AGAIN: [Duration; 4] =
    [Duration::from_millis(300), Duration::from_secs(1), Duration::from_secs(2), Duration::from_secs(4)];
const OPEN_PATIENCE: Duration = Duration::from_secs(15);
/// How long the beginning of the next video is kept for its turn.
const WARM: Duration = Duration::from_secs(5 * 60);
/// An outage shorter than this is covered by what the phone holds.
const BLINK: Duration = Duration::from_secs(4);
/// Some providers accept a request at once and only send the video a good while later.
const FIRST_BYTE: Duration = Duration::from_secs(30);
/// Others only answer once the previous connection is closed, which takes as long as the rest of its video.
const IN_LINE: Duration = Duration::from_secs(1);
/// Shorter than what the phone holds, so a reconnection goes unnoticed.
const STALL: Duration = Duration::from_secs(8);
const TRIES: u32 = 5;
/// The longest wait between two turns, in tenths of a second.
const TURN: u32 = 8;
/// Without internet the TV waits this long, instead of hearing that the video was cut.
const OUTAGE: Duration = Duration::from_secs(60);
const STARVED: Duration = Duration::from_secs(60);
/// A channel is brought back for as long as the TV is on it, but not forever.
const OFF_AIR: Duration = Duration::from_secs(if cfg!(test) { 20 } else { 10 * 60 });
/// How long what was read stays after the TV closes a request, in case the next one can use it.
const LINGER: Duration = Duration::from_secs(3);
/// The TV may first ask the person to allow it.
const FIRST_LINGER: Duration = Duration::from_secs(40);
const LOOK: Duration = Duration::from_millis(250);
/// A TV left this long without anything stops because of it, whoever is to blame.
const HUNGRY: Duration = Duration::from_secs(3);
/// The pieces of a playlist come one at a time.
const HUNGRY_FOR_PIECES: Duration = Duration::from_secs(12);
const QUIET: Duration = Duration::from_secs(2);
/// Until the TV shows the next video, its request of the previous one is left open.
const HOLD: Duration = Duration::from_secs(10 * 60);
/// A TV may read the start and the index at the end of one file at the same time.
const AT_ONCE: usize = 2;
const PIECES_AT_ONCE: usize = 6;
const PEEK: usize = 16 * 1024;
const MAX_TEXT: usize = 4 * 1024 * 1024;

static CLIENT: Lazy<Client> = Lazy::new(build_http_client);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// Counts a request of the TV for as long as it is being answered.
struct Asking<'a>(&'a AtomicUsize);

impl<'a> Asking<'a> {
    fn new(source: &'a Source) -> Self {
        source.asking.fetch_add(1, Ordering::AcqRel);
        source.whole.store(false, Ordering::Release);
        Asking(&source.asking)
    }
}

impl Drop for Asking<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Who asks the provider, how it has been answering, and the connections open with it.
struct Source {
    headers: HeaderMap,
    /// Something of the video already came, so a failure is not about its address.
    arrived: AtomicBool,
    failed_at: Mutex<Option<Instant>>,
    /// Since when nothing comes, although it is being asked for.
    out: Mutex<Option<Instant>>,
    /// The requests of the TV being answered.
    asking: AtomicUsize,
    /// The last request of the TV got all that it asked for.
    whole: AtomicBool,
    halted: AtomicBool,
    reading: Mutex<Vec<Weak<Feed>>>,
    /// What was read and waits for the TV to ask, numbered by the order it came.
    parked: Mutex<(u64, Option<Arc<Feed>>)>,
}

impl Source {
    fn new(video: &Video) -> Self {
        let mut headers = HeaderMap::new();
        for (k, v) in &video.headers {
            if let (Ok(k), Ok(v)) = (HeaderName::from_bytes(k.as_bytes()), HeaderValue::from_str(v)) {
                headers.insert(k, v);
            }
        }
        if let Some(agent) = video.user_agent.as_deref().filter(|a| !a.is_empty()) {
            if let Ok(agent) = HeaderValue::from_str(agent) {
                headers.insert(USER_AGENT, agent);
            }
        }
        Source {
            headers,
            arrived: AtomicBool::new(false),
            failed_at: Mutex::new(None),
            out: Mutex::new(None),
            asking: AtomicUsize::new(0),
            whole: AtomicBool::new(false),
            halted: AtomicBool::new(false),
            reading: Mutex::default(),
            parked: Mutex::default(),
        }
    }

    fn came(&self) {
        self.arrived.store(true, Ordering::Release);
    }

    fn failed(&self) {
        // Before anything came, it is about the address, and not an outage.
        if self.arrived.load(Ordering::Acquire) {
            *lock(&self.failed_at) = Some(Instant::now());
            lock(&self.out).get_or_insert_with(Instant::now);
        }
    }

    fn worked(&self) {
        self.came();
        if lock(&self.out).take().is_some_and(|t| t.elapsed() < BLINK) {
            *lock(&self.failed_at) = None;
        }
    }

    fn dry(&self) -> bool {
        lock(&self.out).is_some() && self.is_asked()
    }

    fn is_fed(&self) -> bool {
        lock(&self.out).is_none() && (self.is_asked() || self.whole.load(Ordering::Acquire))
    }

    fn is_asked(&self) -> bool {
        self.asking.load(Ordering::Acquire) > 0
    }

    fn cool(&self) {
        drop(lock(&self.parked).1.take());
    }

    fn finished(&self) -> bool {
        self.arrived.load(Ordering::Acquire)
            && lock(&self.reading).iter().filter_map(|f| f.upgrade()).all(|f| f.is_over())
    }

    fn starved(&self) -> bool {
        lock(&self.failed_at).is_some_and(|t| t.elapsed() < STARVED)
    }

    fn failed_after(&self, moment: Instant) -> bool {
        lock(&self.failed_at).is_some_and(|t| t > moment)
    }

    fn is_halted(&self) -> bool {
        self.halted.load(Ordering::Acquire)
    }

    /// Frees the account at once; the TV's own requests stay open.
    fn halt(&self) {
        self.halted.store(true, Ordering::Release);
        self.cool();
        for feed in lock(&self.reading).drain(..).filter_map(|f| f.upgrade()) {
            feed.stop();
        }
    }

    /// Ends all but the `keep` latest connections.
    fn keep_latest(&self, keep: usize) {
        let mut reading = lock(&self.reading);
        reading.retain(|f| f.strong_count() > 0);
        let older = reading.len().saturating_sub(keep);
        for feed in reading.drain(..older).filter_map(|f| f.upgrade()) {
            feed.stop();
        }
    }

    fn add(&self, feed: &Arc<Feed>, at_once: usize) {
        {
            let mut reading = lock(&self.reading);
            reading.retain(|f| f.as_ptr() != Arc::as_ptr(feed));
            reading.push(Arc::downgrade(feed));
        }
        self.keep_latest(at_once);
        if self.is_halted() {
            feed.stop();
        }
    }

    /// Takes what an earlier request left, if it can go on from `at`. What cannot is closed, unless this
    /// is only a look at the index: the TV comes back from it.
    fn claim(&self, at: u64, only_a_look: bool) -> Option<Arc<Feed>> {
        let parked = &mut lock(&self.parked).1;
        if parked.as_ref().is_some_and(|f| !f.holds(at)) {
            if !only_a_look {
                *parked = None;
            }
            return None;
        }
        parked.take()
    }

    fn claim_any(&self) -> Option<Arc<Feed>> {
        lock(&self.parked).1.take().filter(|f| !f.is_over())
    }

    fn park(self: &Arc<Self>, feed: Arc<Feed>, linger: Duration) {
        if self.is_halted() {
            return;
        }
        let number = {
            let mut parked = lock(&self.parked);
            *parked = (parked.0 + 1, Some(feed));
            parked.0
        };
        let me = Arc::downgrade(self);
        NET.spawn(async move {
            tokio::time::sleep(linger).await;
            let Some(me) = me.upgrade() else { return };
            let mut parked = lock(&me.parked);
            if parked.0 == number {
                parked.1 = None;
            }
        });
    }

    async fn ask(&self, url: &str, range: Option<(u64, Option<u64>)>) -> io::Result<Response> {
        let mut ask = CLIENT.get(url).headers(self.headers.clone());
        if let Some((first, last)) = range {
            let last = last.map(|l| l.to_string()).unwrap_or_default();
            ask = ask.header(RANGE, format!("bytes={first}-{last}"));
        }
        send_again_if_lost(ask).await.map_err(|e| io::Error::new(io::ErrorKind::NotConnected, e))
    }

    /// Goes straight to where the file was found last time, falling back to its own address: a jump or a
    /// cut takes less than what the TV has stored.
    async fn ask_remembering(&self, url: &str, range: Option<(u64, Option<u64>)>) -> io::Result<Response> {
        if range.is_none() {
            return self.ask(url, range).await;
        }
        if let Some(known) = ADDRESSES.get(url) {
            let answer = tokio::time::timeout(addresses::ANSWER_LIMIT, self.ask(&known, range)).await;
            if let Ok(Ok(r)) = answer {
                if r.status() == StatusCode::PARTIAL_CONTENT {
                    return Ok(r);
                }
            }
            ADDRESSES.forget(url);
        }
        let r = self.ask(url, range).await?;
        ADDRESSES.remember(url, &r);
        Ok(r)
    }

    /// Asks until the provider delivers, for as long as its refusals come quickly.
    async fn open(&self, url: &str, range: Option<(u64, Option<u64>)>) -> io::Result<Response> {
        let started = Instant::now();
        let mut waits = OPEN_AGAIN.into_iter();
        loop {
            let failure = match self.ask_remembering(url, range).await {
                Ok(r) if r.status().is_success() => {
                    let begins = range.map_or(0, |(first, _)| first);
                    // Anything else would splice the wrong part into the video.
                    let fits = r.status() != StatusCode::PARTIAL_CONTENT && begins == 0
                        || first_of(&r).is_some_and(|f| f == begins);
                    if fits {
                        return Ok(r);
                    }
                    return Err(fail("no ranges"));
                }
                Ok(r) if matches!(r.status().as_u16(), 404 | 410 | 416) => {
                    return Err(fail(&format!("answer {}", r.status().as_u16())));
                }
                Ok(r) => fail(&format!("answer {}", r.status().as_u16())),
                Err(e) => e,
            };
            self.failed();
            // The account may allow a single connection.
            self.keep_latest(1);
            let Some(wait) = waits.next().filter(|_| started.elapsed() < OPEN_PATIENCE) else { return Err(failure) };
            tokio::time::sleep(wait).await;
        }
    }

    /// Opens a video and waits for its first bytes: some providers refuse a busy account with a
    /// successful answer that has nothing in it.
    async fn open_delivering(&self, url: &str, range: Option<(u64, Option<u64>)>) -> io::Result<(Response, Bytes)> {
        let started = Instant::now();
        let mut waits = OPEN_AGAIN.into_iter();
        loop {
            let mut r = self.open(url, range).await?;
            if let Ok(Ok(Some(first))) = tokio::time::timeout(FIRST_BYTE, r.chunk()).await {
                self.came();
                return Ok((r, first));
            }
            // Closed before asking again.
            drop(r);
            ADDRESSES.forget(url);
            let Some(wait) = waits.next().filter(|_| started.elapsed() < OPEN_PATIENCE) else {
                return Err(fail("nothing came"));
            };
            tokio::time::sleep(wait).await;
        }
    }
}

fn text_of(r: &Response, name: HeaderName) -> &str {
    r.headers().get(name).and_then(|v| v.to_str().ok()).unwrap_or("")
}

fn length(r: &Response) -> Option<u64> {
    text_of(r, CONTENT_LENGTH).trim().parse().ok()
}

fn total(r: &Response) -> Option<u64> {
    text_of(r, CONTENT_RANGE).rsplit_once('/')?.1.trim().parse().ok()
}

fn first_of(r: &Response) -> Option<u64> {
    text_of(r, CONTENT_RANGE).trim().strip_prefix("bytes ")?.split('-').next()?.trim().parse().ok()
}

/// Counts failures, and says when it is time to give up.
struct Patience {
    tries: u32,
    since: Option<Instant>,
}

impl Patience {
    fn new() -> Self {
        Patience { tries: 0, since: None }
    }

    fn worked(&mut self, source: &Source) {
        source.worked();
        *self = Patience::new();
    }

    /// False when there is no point in going on.
    async fn failed(&mut self, source: &Source, limit: Duration) -> bool {
        source.failed();
        // The account may allow a single connection.
        source.keep_latest(1);
        let since = *self.since.get_or_insert_with(Instant::now);
        self.tries += 1;
        let may_return = source.arrived.load(Ordering::Acquire) && since.elapsed() < limit;
        if source.is_halted() || self.tries >= TRIES && !may_return {
            return false;
        }
        tokio::time::sleep(Duration::from_millis(500) * self.tries.min(TRIES - 1)).await;
        true
    }
}

#[derive(Clone)]
struct Piece {
    url: String,
    start: u64,
    size: u64,
}

/// A video of the provider, whole or in pieces, with a beginning that may be written here.
pub struct SiteFile {
    head: Bytes,
    pieces: Arc<Vec<Piece>>,
    source: Arc<Source>,
    mime: String,
    duration_ms: i64,
    size: u64,
    delivered: AtomicBool,
}

impl SiteFile {
    fn new(head: Vec<u8>, pieces: Vec<(String, u64)>, source: Arc<Source>, mime: String, duration_ms: i64) -> Self {
        let mut start = head.len() as u64;
        let pieces: Vec<Piece> = pieces
            .into_iter()
            .map(|(url, size)| {
                start += size;
                Piece { url, start: start - size, size }
            })
            .collect();
        SiteFile {
            head: head.into(),
            pieces: Arc::new(pieces),
            source,
            mime,
            duration_ms,
            size: start,
            delivered: AtomicBool::new(false),
        }
    }

    fn read_from(&self, at: u64) -> Arc<Feed> {
        let feed = self.source.claim(at, watched_little(at, self.size)).unwrap_or_else(|| {
            let (source, pieces) = (self.source.clone(), self.pieces.clone());
            Feed::start(at, move |core| fill(core, source, pieces, at, None))
        });
        self.source.add(&feed, AT_ONCE);
        feed
    }
}

/// So close to the end that it can only be the index.
fn watched_little(at: u64, size: u64) -> bool {
    size - at < size / 30
}

/// Brings the pieces from `at` on. A cut goes on from where it was.
async fn fill(core: Arc<Core>, source: Arc<Source>, pieces: Arc<Vec<Piece>>, mut at: u64, mut open: Option<Response>) {
    let mut patience = Patience::new();
    let Some(end) = pieces.last().map(|p| p.start + p.size) else { return };
    while at < end {
        core.room().await;
        let piece = &pieces[pieces.partition_point(|p| p.start <= at) - 1];
        let until = piece.start + piece.size;
        let response = match open.take() {
            Some(r) => Ok(r),
            None => {
                let mut opening = pin!(source.open(&piece.url, Some((at - piece.start, Some(piece.size - 1)))));
                match tokio::time::timeout(IN_LINE, &mut opening).await {
                    Ok(answer) => answer,
                    Err(_) => {
                        source.keep_latest(1);
                        opening.await
                    }
                }
            }
        };
        if let Ok(mut r) = response {
            let mut wait = FIRST_BYTE;
            if let Ok(first) = tokio::time::timeout(IN_LINE, r.chunk()).await {
                let Ok(Some(mut chunk)) = first else {
                    ADDRESSES.forget(&piece.url);
                    if !patience.failed(&source, OUTAGE).await {
                        return;
                    }
                    continue;
                };
                chunk.truncate((until - at) as usize);
                at += chunk.len() as u64;
                core.push(chunk);
                patience.worked(&source);
                wait = STALL;
            } else {
                source.keep_latest(1);
            }
            while at < until {
                let Ok(Ok(Some(mut chunk))) = tokio::time::timeout(wait, r.chunk()).await else { break };
                chunk.truncate((until - at) as usize);
                at += chunk.len() as u64;
                core.push(chunk);
                patience.worked(&source);
                wait = STALL;
                core.room().await;
            }
        }
        if at < until && !patience.failed(&source, OUTAGE).await {
            return;
        }
    }
}

/// The provider's connection is already closed. The TV keeps its own until it shows the next video:
/// closed now, it would put an error on the screen.
fn hold(out: &mut dyn Write) -> io::Result<()> {
    let since = Instant::now();
    while since.elapsed() < HOLD {
        std::thread::sleep(Duration::from_millis(50));
        out.flush()?;
    }
    Err(fail("not wanted any more"))
}

impl TvFile for SiteFile {
    fn size(&self) -> u64 {
        self.size
    }
    fn mime(&self) -> &str {
        &self.mime
    }
    fn duration_ms(&self) -> i64 {
        self.duration_ms
    }
    fn delivered(&self) -> bool {
        self.delivered.load(Ordering::Acquire)
    }
    fn starved(&self) -> bool {
        self.source.starved()
    }
    fn failed_after(&self, moment: Instant) -> bool {
        self.source.failed_after(moment)
    }
    fn halt(&self) {
        self.source.halt();
    }
    fn dry(&self) -> bool {
        self.source.dry()
    }
    fn is_asked(&self) -> bool {
        self.source.is_asked()
    }
    fn is_fed(&self) -> bool {
        self.source.is_fed()
    }
    fn cool(&self) {
        self.source.cool();
    }
    fn warm(self: Arc<Self>) {
        let feed = self.read_from(self.head.len() as u64);
        self.source.park(feed, WARM);
    }
    fn finished(&self) -> bool {
        self.source.finished()
    }

    fn write(&self, from: u64, to: u64, out: &mut dyn Write) -> io::Result<()> {
        let _asking = Asking::new(&self.source);
        let head = self.head.len() as u64;
        if from < head {
            out.write_all(&self.head[from as usize..to.min(head) as usize])?;
        }
        let mut at = from.max(head);
        if at < to {
            let mut feed = self.read_from(at);
            let mut taken = 0;
            let mut fed = Instant::now();
            let sent = loop {
                if at >= to {
                    break Ok(());
                }
                match feed.next(at, LOOK) {
                    Next::Data(chunk) => {
                        let n = (chunk.len() as u64).min(to - at) as usize;
                        if let Err(e) = out.write_all(&chunk[..n]) {
                            break Err(e);
                        }
                        at += n as u64;
                        fed = Instant::now();
                        taken = 0;
                    }
                    _ if self.source.is_halted() => return hold(out),
                    // Its connection went to another request of the TV, which is already served.
                    Next::Over if feed.was_stopped() && fed.elapsed() < OUTAGE => {
                        // The TV may keep more requests open than the provider allows: they take turns,
                        // and in an outage none of them gets anything for a while.
                        if let Err(e) = out.flush() {
                            return Err(e);
                        }
                        std::thread::sleep(Duration::from_millis(100) * taken.min(TURN));
                        taken += 1;
                        feed = self.read_from(at);
                    }
                    Next::Wait => {
                        if fed.elapsed() > HUNGRY {
                            self.source.failed();
                        }
                        if let Err(e) = out.flush() {
                            break Err(e);
                        }
                    }
                    Next::Over => return Err(fail("video cut")),
                }
            };
            // The TV closes one request and sends the next almost together.
            if at < self.size {
                self.source.park(feed, LINGER);
            }
            sent?;
        }
        self.source.whole.store(true, Ordering::Release);
        if watched(from, to, self.size) {
            self.delivered.store(true, Ordering::Release);
        }
        Ok(())
    }
}

/// A channel: no size, no end, and no way back.
pub struct LiveFile {
    url: String,
    source: Arc<Source>,
    list: bool,
    packets: bool,
    mime: String,
    off: AtomicBool,
}

impl LiveFile {
    fn tune(&self, open: Option<(Response, Bytes)>) -> Arc<Feed> {
        let (source, url, packets) = (self.source.clone(), self.url.clone(), self.packets);
        if self.list {
            Feed::start(0, move |core| fill_from_list(core, source, url))
        } else {
            Feed::start(0, move |core| fill_live(core, source, url, packets, open))
        }
    }
}

async fn fill_live(core: Arc<Core>, source: Arc<Source>, url: String, packets: bool, mut open: Option<(Response, Bytes)>) {
    let mut patience = Patience::new();
    let mut cutter = Packets::default();
    let mut line = Timeline::default();
    loop {
        let mut first = None;
        let response = match open.take() {
            Some((r, chunk)) => {
                first = Some(chunk);
                Ok(r)
            }
            None => source.open(&url, None).await,
        };
        if let Ok(mut r) = response {
            let mut wait = FIRST_BYTE;
            loop {
                let chunk = match first.take() {
                    Some(chunk) => chunk,
                    None => match tokio::time::timeout(wait, r.chunk()).await {
                        Ok(Ok(Some(chunk))) => chunk,
                        _ => break,
                    },
                };
                core.push(if packets { line.pass(&cutter.whole(&chunk)).into() } else { chunk });
                patience.worked(&source);
                wait = STALLED;
                core.room().await;
            }
        }
        if !packets {
            return; // only MPEG-TS can be joined
        }
        cutter.cut();
        core.push(line.reconnected().into());
        if !patience.failed(&source, OFF_AIR).await {
            return;
        }
    }
}

async fn fill_from_list(core: Arc<Core>, source: Arc<Source>, url: String) {
    let mut patience = Patience::new();
    let mut sent: HashSet<String> = HashSet::new();
    let mut line = Timeline::default();
    loop {
        let Ok((at, text)) = text(&url, &source).await else {
            if !patience.failed(&source, OFF_AIR).await {
                return;
            }
            continue;
        };
        let list = playlist(&at, &text);
        // Near the live edge, but with something to spare.
        let skip = if sent.is_empty() { list.pieces.len().saturating_sub(3) } else { 0 };
        let mut news = false;
        for piece in list.pieces.iter().skip(skip) {
            if !sent.insert(piece.clone()) {
                continue;
            }
            news = true;
            core.room().await;
            if send_piece(&core, &source, &mut line, piece).await {
                patience.worked(&source);
            } else if !patience.failed(&source, OFF_AIR).await {
                return;
            }
        }
        if sent.len() > 500 {
            sent.retain(|s| list.pieces.contains(s));
        }
        let pause = list.durations_ms.last().map_or(2_000, |d| (d / 2).clamp(500, 4_000)) as u64;
        tokio::time::sleep(Duration::from_millis(if news { pause / 2 } else { pause })).await;
    }
}

/// A piece missing is a jump in the picture: it is asked for again, and what was sent is not repeated.
async fn send_piece(core: &Core, source: &Source, line: &mut Timeline, piece: &str) -> bool {
    let mut sent = 0;
    let mut cutter = Packets::default();
    for attempt in 0..3u64 {
        tokio::time::sleep(Duration::from_millis(300 * attempt)).await;
        let answer = source.ask(piece, None).await.ok().filter(|r| r.status().is_success());
        let Some(mut r) = answer else {
            source.failed();
            continue;
        };
        let mut skip = sent;
        loop {
            match tokio::time::timeout(STALLED, r.chunk()).await {
                Ok(Ok(Some(chunk))) if skip >= chunk.len() => skip -= chunk.len(),
                Ok(Ok(Some(chunk))) => {
                    let news = chunk.slice(std::mem::take(&mut skip)..);
                    sent += news.len();
                    core.push(line.pass(&cutter.whole(&news)).into());
                }
                Ok(Ok(None)) => return true,
                _ => break,
            }
        }
    }
    false
}

impl TvFile for LiveFile {
    fn size(&self) -> u64 {
        0
    }
    fn is_live(&self) -> bool {
        true
    }
    fn mime(&self) -> &str {
        &self.mime
    }
    fn starved(&self) -> bool {
        self.source.starved()
    }
    fn failed_after(&self, moment: Instant) -> bool {
        self.source.failed_after(moment)
    }
    fn halt(&self) {
        self.source.halt();
    }
    fn went_off(&self) -> bool {
        self.off.load(Ordering::Acquire)
    }
    fn dry(&self) -> bool {
        self.source.dry()
    }
    fn is_asked(&self) -> bool {
        self.source.is_asked()
    }
    fn is_fed(&self) -> bool {
        self.source.is_fed()
    }
    fn cool(&self) {
        self.source.cool();
    }

    fn write(&self, _from: u64, _to: u64, out: &mut dyn Write) -> io::Result<()> {
        let _asking = Asking::new(&self.source);
        let feed = self.source.claim_any().unwrap_or_else(|| self.tune(None));
        self.source.add(&feed, 1);
        let mut at = feed.first();
        let mut spoke = Instant::now();
        let mut fed = Instant::now();
        let hungry = if self.list { HUNGRY_FOR_PIECES } else { HUNGRY };
        loop {
            match feed.next(at, LOOK) {
                Next::Data(chunk) => {
                    at += chunk.len() as u64;
                    (spoke, fed) = (Instant::now(), Instant::now());
                    if let Err(e) = out.write_all(&chunk) {
                        self.source.park(feed, LINGER);
                        return Err(e);
                    }
                }
                _ if self.source.is_halted() => return hold(out),
                Next::Wait if self.packets && spoke.elapsed() > QUIET => {
                    spoke = Instant::now();
                    if fed.elapsed() > hungry {
                        self.source.failed();
                    }
                    out.write_all(&silence())?;
                }
                Next::Wait => out.flush()?,
                Next::Over => {
                    if !feed.was_stopped() {
                        self.off.store(true, Ordering::Release);
                    }
                    return Err(fail("off the air"));
                }
            }
        }
    }
}

/// What is inside, by its first bytes: providers often say anything.
fn kind_of(first: &[u8], url: &str, said: &str) -> &'static str {
    let path = url.split(['?', '#']).next().unwrap_or("").to_lowercase();
    match first {
        f if f.get(4..8) == Some(b"ftyp") => "mp4",
        [0x1A, 0x45, 0xDF, 0xA3, ..] => "mkv",
        [0x47, ..] if first.get(188).is_none_or(|b| *b == 0x47) => "ts",
        f if f.starts_with(b"RIFF") => "avi",
        f if f.starts_with(b"FLV") => "flv",
        [0, 0, 1, 0xBA, ..] => "mpg",
        _ if path.ends_with(".mkv") || said.contains("matroska") => "mkv",
        _ if path.ends_with(".ts") || said.contains("mp2t") => "ts",
        _ if path.ends_with(".avi") => "avi",
        _ => "mp4",
    }
}

/// The name this TV gives to a kind of video: with another, it would refuse one that it plays.
fn mime_for(kind: &str, accepted: &str) -> String {
    let names: &[&str] = match kind {
        "mkv" => &["video/x-matroska", "video/x-mkv", "video/mkv", "video/matroska"],
        "ts" => &["video/mp2t", "video/vnd.dlna.mpeg-tts", "video/mpeg"],
        "avi" => &["video/x-msvideo", "video/avi", "video/x-avi", "video/divx"],
        "flv" => &["video/x-flv", "video/flv"],
        "mpg" => &["video/mpeg", "video/mp2p"],
        _ => &["video/mp4"],
    };
    let accepted = accepted.to_lowercase();
    names.iter().find(|n| accepted.contains(&format!(":{n}:"))).unwrap_or(&names[0]).to_string()
}

pub type Opened = Arc<dyn TvFile>;

/// Finds out what `video` is and starts reading it, so that the TV has something to show at once. Ends
/// as soon as `wanted` turns false: a video nobody waits for must not hold the account.
pub fn open(video: &Video, accepted: &str, wanted: &AtomicBool) -> io::Result<Opened> {
    NET.block_on(async {
        let given_up = async {
            while wanted.load(Ordering::Acquire) {
                tokio::time::sleep(Duration::from_millis(30)).await;
            }
        };
        tokio::select! {
            opened = open_video(video, accepted) => opened,
            _ = given_up => Err(fail("not wanted any more")),
        }
    })
}

async fn open_video(video: &Video, accepted: &str) -> io::Result<Opened> {
    let source = Arc::new(Source::new(video));
    if video.url.to_lowercase().contains(".m3u8") {
        return open_list(&video.url, source, accepted).await;
    }
    let (r, first) = source.open_delivering(&video.url, (!video.live).then_some((0, None))).await?;
    let said = text_of(&r, CONTENT_TYPE).to_lowercase();
    if said.contains("mpegurl") || first.starts_with(b"#EXTM3U") {
        drop(r);
        return open_list(&video.url, source, accepted).await;
    }
    if said.starts_with("text/") {
        return Err(fail("a page, not a video"));
    }
    let kind = kind_of(&first, &video.url, &said);
    let mime = mime_for(kind, accepted);
    let size = total(&r).or_else(|| length(&r)).filter(|n| *n > 0 && !video.live);
    let Some(size) = size else {
        let live = LiveFile { url: video.url.clone(), source: source.clone(), list: false, packets: kind == "ts", mime, off: AtomicBool::new(false) };
        let feed = live.tune(Some((r, first)));
        source.add(&feed, 1);
        source.park(feed, FIRST_LINGER);
        return Ok(Arc::new(live));
    };
    let file = SiteFile::new(Vec::new(), vec![(video.url.clone(), size)], source.clone(), mime, 0);
    let pieces = file.pieces.clone();
    let filling = source.clone();
    let feed = Feed::start(0, move |core| {
        let at = first.len() as u64;
        core.push(first);
        fill(core, filling, pieces, at, Some(r))
    });
    source.add(&feed, AT_ONCE);
    source.park(feed, FIRST_LINGER);
    Ok(Arc::new(file))
}

/// What waits in the TV's queue. The provider is asked only when the TV goes to it, or when the account
/// has room: with a single connection, asking before would take the current video away.
pub struct LaterFile {
    video: Video,
    accepted: String,
    mime: String,
    allowed: AtomicBool,
    wanted: AtomicBool,
    missing: AtomicBool,
    opening: Mutex<()>,
    opened: OnceLock<Opened>,
}

impl LaterFile {
    pub fn new(video: &Video, accepted: &str) -> Self {
        let kind = if video.live || video.url.to_lowercase().contains(".m3u8") { "ts" } else { kind_of(&[], &video.url, "") };
        LaterFile {
            video: video.clone(),
            accepted: accepted.into(),
            mime: mime_for(kind, accepted),
            allowed: AtomicBool::new(false),
            wanted: AtomicBool::new(true),
            missing: AtomicBool::new(false),
            opening: Mutex::default(),
            opened: OnceLock::new(),
        }
    }

    fn open_now(&self) -> io::Result<()> {
        let _one = lock(&self.opening);
        if self.opened.get().is_none() {
            let _ = self.opened.set(open(&self.video, &self.accepted, &self.wanted)?);
        }
        Ok(())
    }
}

impl TvFile for LaterFile {
    fn size(&self) -> u64 {
        self.opened.get().map_or(0, |f| f.size())
    }
    fn mime(&self) -> &str {
        self.opened.get().map_or(&self.mime, |f| f.mime())
    }
    fn duration_ms(&self) -> i64 {
        self.opened.get().map_or(0, |f| f.duration_ms())
    }
    fn is_live(&self) -> bool {
        self.opened.get().map_or(self.video.live, |f| f.is_live())
    }
    fn halt(&self) {
        self.wanted.store(false, Ordering::Release);
        if let Some(f) = self.opened.get() {
            f.halt();
        }
    }
    fn cool(&self) {
        if let Some(f) = self.opened.get() {
            f.cool();
        }
    }
    fn warm(self: Arc<Self>) {
        self.allow();
        std::thread::spawn(move || {
            if self.open_now().is_ok() {
                if let Some(f) = self.opened.get() {
                    f.clone().warm();
                }
            }
        });
    }
    fn allow(&self) {
        self.allowed.store(true, Ordering::Release);
    }
    fn is_open(&self) -> bool {
        self.opened.get().is_some()
    }
    fn is_missing(&self) -> bool {
        self.missing.load(Ordering::Acquire)
    }
    /// The TV is kept waiting whatever happens: an error would take it out of the video.
    fn wait_open(&self, cut: &AtomicBool) -> io::Result<()> {
        loop {
            if cut.load(Ordering::Acquire) {
                return Err(fail("not wanted any more"));
            }
            if self.is_open() {
                return Ok(());
            }
            let may = self.allowed.load(Ordering::Acquire) && self.wanted.load(Ordering::Acquire) && !self.is_missing();
            match if may { self.open_now() } else { Ok(()) } {
                Err(e) if e.kind() != io::ErrorKind::NotConnected && self.wanted.load(Ordering::Acquire) => {
                    self.missing.store(true, Ordering::Release);
                }
                _ => std::thread::sleep(Duration::from_millis(20)),
            }
        }
    }
    fn delivered(&self) -> bool {
        self.opened.get().is_some_and(|f| f.delivered())
    }
    fn starved(&self) -> bool {
        self.opened.get().is_some_and(|f| f.starved())
    }
    fn failed_after(&self, moment: Instant) -> bool {
        self.opened.get().is_some_and(|f| f.failed_after(moment))
    }
    fn went_off(&self) -> bool {
        self.opened.get().is_some_and(|f| f.went_off())
    }
    fn dry(&self) -> bool {
        self.opened.get().is_some_and(|f| f.dry())
    }
    fn is_asked(&self) -> bool {
        self.opened.get().is_none_or(|f| f.is_asked())
    }
    fn is_fed(&self) -> bool {
        self.opened.get().is_some_and(|f| f.is_fed())
    }
    fn finished(&self) -> bool {
        self.opened.get().is_some_and(|f| f.finished())
    }
    fn write(&self, from: u64, to: u64, out: &mut dyn Write) -> io::Result<()> {
        self.opened.get().ok_or_else(|| fail("not open"))?.write(from, to, out)
    }
}

/// What a list of pieces says.
#[derive(Debug)]
struct Playlist {
    pieces: Vec<String>,
    durations_ms: Vec<i64>,
    start: Option<String>,
    ended: bool,
    usable: bool,
}

async fn open_list(url: &str, source: Arc<Source>, accepted: &str) -> io::Result<Opened> {
    let (url, first) = text(url, &source).await?;
    let (video, sound) = if first.contains("#EXT-X-STREAM-INF") { choose(&url, &first)? } else { (url.clone(), None) };
    let list = if video == url {
        playlist(&url, &first)
    } else {
        let (at, text) = text(&video, &source).await?;
        playlist(&at, &text)
    };
    if !list.usable {
        return Err(fail("playlist of another kind"));
    }
    source.came();
    if !list.ended {
        if sound.is_some() || list.start.is_some() {
            return Err(fail("channel of another kind"));
        }
        let live = LiveFile { url: video, source: source.clone(), list: true, packets: true, mime: mime_for("ts", accepted), off: AtomicBool::new(false) };
        let feed = live.tune(None);
        source.add(&feed, 1);
        source.park(feed, FIRST_LINGER);
        return Ok(Arc::new(live));
    }
    let other = match &sound {
        Some(s) => {
            let (at, text) = text(s, &source).await?;
            Some(playlist(&at, &text)).filter(|o| o.usable).map(Some).ok_or_else(|| fail("sound of another kind"))?
        }
        None => None,
    };
    let length: i64 = list.durations_ms.iter().sum();
    if list.start.is_none() {
        if other.is_some() {
            return Err(fail("sound apart"));
        }
        let (start, _) = peek(&list.pieces[0], &source, 0, 189).await?;
        if start.len() < 189 || start[0] != 0x47 || start[188] != 0x47 {
            return Err(fail("not MPEG-TS"));
        }
        let sizes = futures_util::stream::iter(&list.pieces).map(|p| size(p, &source)).buffered(PIECES_AT_ONCE);
        let sizes: Vec<u64> = sizes.try_collect().await?;
        let pieces = list.pieces.iter().cloned().zip(sizes).collect();
        return Ok(Arc::new(SiteFile::new(Vec::new(), pieces, source, mime_for("ts", accepted), length)));
    }
    let lists: Vec<Playlist> = std::iter::once(list).chain(other).collect();
    let mut tracks = Vec::new();
    for l in &lists {
        let start = l.start.as_ref().ok_or_else(|| fail("sound of another kind"))?;
        tracks.push(mp4::tracks(whole(start, &source).await?.1)?);
    }
    // The sound stays next to its picture: a TV does not look for it at the other end of the file.
    let mut order = Vec::new();
    for (which, l) in lists.iter().enumerate() {
        let mut at = 0;
        for (piece, length) in l.pieces.iter().zip(&l.durations_ms) {
            order.push((at, which, piece.clone()));
            at += length;
        }
    }
    order.sort_by_key(|(at, which, _)| (*at, *which));
    let read = futures_util::stream::iter(&order).map(|(_, _, p)| fragments(p, &source)).buffered(PIECES_AT_ONCE);
    let read: Vec<Fragments> = read.try_collect().await?;
    let mut at = 0;
    let mut pieces = Vec::new();
    for ((_, which, url), (moofs, size)) in order.into_iter().zip(read) {
        for (offset, moof) in moofs {
            mp4::add(&mut tracks[which], &moof, at + offset)?;
        }
        at += size;
        pieces.push((url, size));
    }
    let head = mp4::head(tracks.into_iter().flatten().collect(), at)?;
    Ok(Arc::new(SiteFile::new(head, pieces, source, "video/mp4".into(), length)))
}

fn attributes(line: &str) -> HashMap<String, String> {
    let mut found = HashMap::new();
    let mut rest = line.split_once(':').map_or("", |(_, r)| r);
    while let Some((name, after)) = rest.split_once('=') {
        let (value, next) = match after.strip_prefix('"') {
            Some(quoted) => {
                let (v, r) = quoted.split_once('"').unwrap_or((quoted, ""));
                (v, r.trim_start_matches(','))
            }
            None => after.split_once(',').unwrap_or((after, "")),
        };
        found.insert(name.trim().to_string(), value.to_string());
        rest = next;
    }
    found
}

/// The best picture that any TV plays (H.264 up to 1080 lines), and its sound when it comes apart.
fn choose(url: &str, text: &str) -> io::Result<(String, Option<String>)> {
    let lines: Vec<&str> = text.lines().map(str::trim).collect();
    let mut best = None;
    for (i, line) in lines.iter().enumerate().filter(|(_, l)| l.starts_with("#EXT-X-STREAM-INF:")) {
        let Some(address) = lines[i + 1..].iter().find(|l| !l.is_empty() && !l.starts_with('#')) else { continue };
        let a = attributes(line);
        let h264 = a.get("CODECS").map(|c| c.to_lowercase().contains("avc1"));
        let height: u32 = a.get("RESOLUTION").and_then(|r| r.split_once('x')?.1.parse().ok()).unwrap_or(0);
        let band: u64 = a.get("BANDWIDTH").and_then(|b| b.parse().ok()).unwrap_or(0);
        let rank = (h264 == Some(true), h264.is_none(), height <= 1080, band);
        if best.as_ref().is_none_or(|(r, _, _)| rank > *r) {
            best = Some((rank, a, resolve_url(url, address)));
        }
    }
    let (_, a, address) = best.ok_or_else(|| fail("empty playlist"))?;
    let sound = a.get("AUDIO").and_then(|group| {
        let same: Vec<_> = lines
            .iter()
            .filter(|l| l.starts_with("#EXT-X-MEDIA:"))
            .map(|l| attributes(l))
            .filter(|m| m.get("TYPE").is_some_and(|t| t == "AUDIO") && m.get("GROUP-ID") == Some(group))
            .collect();
        same.iter()
            .find(|m| m.get("DEFAULT").is_some_and(|d| d == "YES"))
            .or(same.first())?
            .get("URI")
            .map(|u| resolve_url(url, u))
    });
    Ok((address, sound))
}

fn playlist(url: &str, text: &str) -> Playlist {
    let mut list = Playlist {
        pieces: Vec::new(),
        durations_ms: Vec::new(),
        start: None,
        ended: text.contains("#EXT-X-ENDLIST") || text.contains("#EXT-X-PLAYLIST-TYPE:VOD"),
        usable: !text.contains("#EXT-X-BYTERANGE"),
    };
    let mut next = 0;
    for line in text.lines().map(str::trim).filter(|l| !l.is_empty()) {
        if let Some(d) = line.strip_prefix("#EXTINF:") {
            next = (d.split(',').next().unwrap_or("").trim().parse::<f64>().unwrap_or(0.0) * 1000.0) as i64;
        } else if line.starts_with("#EXT-X-MAP:") {
            let a = attributes(line);
            let start = resolve_url(url, a.get("URI").map_or("", String::as_str));
            list.usable &= !a.contains_key("BYTERANGE") && list.start.as_ref().is_none_or(|s| *s == start);
            list.start = Some(start);
        } else if line.starts_with("#EXT-X-KEY:") {
            list.usable &= attributes(line).get("METHOD").is_some_and(|m| m == "NONE");
        } else if !line.starts_with('#') {
            list.pieces.push(resolve_url(url, line));
            list.durations_ms.push(std::mem::take(&mut next));
        }
    }
    list.usable &= !list.pieces.is_empty();
    list
}

async fn text(url: &str, source: &Source) -> io::Result<(String, String)> {
    let (at, data) = whole(url, source).await?;
    Ok((at, String::from_utf8_lossy(&data).into_owned()))
}

/// Everything at `url`, and where it was after all.
async fn whole(url: &str, source: &Source) -> io::Result<(String, Vec<u8>)> {
    let mut r = source.open(url, None).await?;
    let at = r.url().to_string();
    let mut out = Vec::new();
    while let Some(chunk) = r.chunk().await.map_err(io::Error::other)? {
        out.extend_from_slice(&chunk);
        if out.len() > MAX_TEXT {
            return Err(fail("too long"));
        }
    }
    Ok((at, out))
}

/// Up to `count` bytes from `from` on, and the size of everything.
async fn peek(url: &str, source: &Source, from: u64, count: usize) -> io::Result<(Vec<u8>, u64)> {
    let mut r = source.open(url, Some((from, Some(from + count as u64 - 1)))).await?;
    let size = if r.status() == StatusCode::PARTIAL_CONTENT { total(&r) } else { length(&r) };
    let size = size.filter(|s| *s > from).ok_or_else(|| fail("no size"))?;
    let most = (count as u64).min(size - from) as usize;
    let mut data = Vec::with_capacity(most);
    while data.len() < most {
        let Some(chunk) = r.chunk().await.map_err(io::Error::other)? else { return Err(fail("piece cut")) };
        data.extend_from_slice(&chunk);
    }
    data.truncate(most);
    Ok((data, size))
}

async fn size(url: &str, source: &Source) -> io::Result<u64> {
    peek(url, source, 0, 1).await.map(|(_, n)| n)
}

/// Each "moof" of a piece with its place, and the size of the piece.
type Fragments = (Vec<(u64, Vec<u8>)>, u64);

async fn fragments(url: &str, source: &Source) -> io::Result<Fragments> {
    let mut found = Vec::new();
    let (mut data, total) = peek(url, source, 0, PEEK).await?;
    let mut base = 0u64;
    let mut at = 0u64;
    while at + 8 <= total {
        let mut need = (total - at).min(16) as usize;
        let mut size = 0;
        for _ in 0..2 {
            if at < base || at + need as u64 > base + data.len() as u64 {
                data = peek(url, source, at, need.max(PEEK)).await?.0;
                base = at;
                if data.len() < need {
                    return Err(fail("piece cut"));
                }
            }
            let i = (at - base) as usize;
            size = match mp4::u32_at(&data, i)? as u64 {
                0 => total - at,
                1 => mp4::i64_at(&data, i + 8)? as u64,
                s => s,
            };
            if size < 8 || size > total - at {
                return Err(fail("strange piece"));
            }
            if &data[i + 4..i + 8] != b"moof" {
                break;
            }
            if size > MAX_TEXT as u64 {
                return Err(fail("strange piece"));
            }
            if data.len() - i >= size as usize {
                found.push((at, data[i..i + size as usize].to_vec()));
                break;
            }
            need = size as usize;
        }
        at += size;
    }
    if found.is_empty() { Err(fail("piece without video")) } else { Ok((found, total)) }
}

/// Whether the account of `url` allows another connection while a video plays. Unknown means no: a
/// second one could take the video away from the TV.
pub fn has_spare_connection(url: &str) -> bool {
    static KNOWN: Lazy<Mutex<VecDeque<(String, bool)>>> = Lazy::new(Mutex::default);
    let Some(account) = account_of(url) else { return false };
    if let Some((_, spare)) = lock(&KNOWN).iter().find(|(a, _)| *a == account) {
        return *spare;
    }
    let spare = NET.block_on(async {
        let answer = tokio::time::timeout(Duration::from_secs(10), CLIENT.get(&account).send()).await.ok()?.ok()?;
        let about: serde_json::Value = answer.json().await.ok()?;
        let most = &about["user_info"]["max_connections"];
        most.as_i64().or_else(|| most.as_str()?.trim().parse().ok()).map(|n| n >= 2)
    });
    // What could not be asked is asked again.
    let Some(spare) = spare else { return false };
    let mut known = lock(&KNOWN);
    known.push_back((account, spare));
    if known.len() > 16 {
        known.pop_front();
    }
    spare
}

fn account_of(url: &str) -> Option<String> {
    let mut u = url::Url::parse(url).ok()?;
    let parts: Vec<String> = u.path_segments()?.map(str::to_string).collect();
    let [kind, user, password, _] = parts.as_slice() else { return None };
    if !matches!(kind.as_str(), "movie" | "series" | "live") {
        return None;
    }
    u.set_path("/player_api.php");
    // Already escaped, as they are in the address.
    u.set_query(Some(&format!("username={user}&password={password}")));
    Some(u.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_list_gives_the_h264_with_its_sound() {
        let text = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"x, y\",DEFAULT=YES,URI=\"sound/s.m3u8\"\n\
            #EXT-X-STREAM-INF:BANDWIDTH=9,CODECS=\"av01\"\nnone.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=5,RESOLUTION=1280x720,CODECS=\"avc1,mp4a\",AUDIO=\"a\"\n720.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=8,RESOLUTION=3840x2160,CODECS=\"avc1\"\n4k.m3u8\n";
        let (video, sound) = choose("https://s.com/a/m.m3u8", text).unwrap();
        assert_eq!(video, "https://s.com/a/720.m3u8");
        assert_eq!(sound.as_deref(), Some("https://s.com/a/sound/s.m3u8"));
    }

    #[test]
    fn a_secret_list_or_one_in_parts_does_not_serve() {
        assert!(playlist("https://s.com/m.m3u8", "#EXTINF:4,\na.ts\n").usable);
        for bad in [
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:4,\na.ts\n",
            "#EXTINF:4,\n#EXT-X-BYTERANGE:9@0\na.ts\n",
            "#EXTM3U\n",
        ] {
            assert!(!playlist("https://s.com/m.m3u8", bad).usable, "{bad}");
        }
    }

    #[test]
    fn each_tv_hears_the_name_it_knows() {
        assert_eq!(kind_of(&[0x1A, 0x45, 0xDF, 0xA3, 1], "http://s/1.mp4", "video/mp4"), "mkv");
        assert_eq!(kind_of(b"????", "http://s/1.mkv?a=1", ""), "mkv");
        assert_eq!(mime_for("mkv", "http-get:*:video/x-mkv:*,http-get:*:video/mp4:*"), "video/x-mkv");
        assert_eq!(mime_for("mkv", ""), "video/x-matroska");
        assert_eq!(mime_for("ts", "http-get:*:video/vnd.dlna.mpeg-tts:DLNA"), "video/vnd.dlna.mpeg-tts");
    }

    #[test]
    fn the_account_is_read_from_the_address() {
        assert_eq!(
            account_of("http://s.com:80/movie/me/a%20b/12.mkv").as_deref(),
            Some("http://s.com/player_api.php?username=me&password=a%20b")
        );
        assert_eq!(account_of("https://s.com/film.mp4"), None);
    }
}
