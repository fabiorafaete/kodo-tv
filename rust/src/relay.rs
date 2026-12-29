//! Keeps the video relayed to TVs from holding more provider connections than it needs.
//!
//! Many accounts allow a single stream at a time. A TV that changes channel, or loses the network,
//! may leave its previous request half open, and that would lock the account for the next video.

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::ErrorKind;
use std::net::IpAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::Response;
use futures_util::stream::BoxStream;
use futures_util::StreamExt;
use tokio::sync::{oneshot, watch};

use crate::proxy::{open_patiently, AppState};

/// A player may read the start and the index at the end of one file at the same time.
const REQUESTS_PER_FILE: usize = 2;
const ADDRESS_LIFETIME: Duration = Duration::from_secs(300);
const MAX_ADDRESSES: usize = 64;
/// About a minute of a Full HD film, enough to ride out a slow provider or a weak Wi-Fi.
const READ_AHEAD: u64 = 32 * 1024 * 1024;
/// Players read the start of a file, look at its index, and come back to the start.
const KEEP_BEHIND: u64 = 4 * 1024 * 1024;
/// How long what was read stays after the TV closes a request, in case the next one can use it.
const LINGER: Duration = Duration::from_secs(3);
/// The TV closes one request and sends the next almost together, in any order.
const HAND_OVER: Duration = Duration::from_millis(300);
/// Shorter than what the TV has stored, so a reconnection goes unnoticed.
const STALL_LIMIT: Duration = Duration::from_secs(8);
/// A live channel cannot be resumed, so it gets longer to come back by itself.
const LIVE_STALL_LIMIT: Duration = Duration::from_secs(15);
/// Some providers accept a request at once and only send the video a good while later. Asking again
/// would put it back at the end of the line, and it would never start.
const FIRST_BYTE_LIMIT: Duration = Duration::from_secs(30);
const MAX_RECONNECTIONS: u64 = 5;

struct Relay {
    item: String,
    _cancel: oneshot::Sender<()>,
    feed: Option<Arc<Feed>>,
}

#[derive(Default)]
pub struct Relays {
    active: Mutex<HashMap<IpAddr, Vec<Relay>>>,
    addresses: Mutex<HashMap<String, (String, Instant)>>,
    /// Videos the provider did not deliver the last time they were asked for.
    unreached: Mutex<HashSet<String>>,
}

impl Relays {
    /// Registers a request of `item`, ending the ones it replaces. The receiver resolves when a
    /// later request replaces this one.
    pub fn begin(&self, tv: IpAddr, item: &str, whole_file: bool) -> oneshot::Receiver<()> {
        let (cancel, cancelled) = oneshot::channel();
        let mut active = self.active.lock().expect("relay lock");
        let relays = active.entry(tv).or_default();
        relays.retain(|r| r.item == item && !r._cancel.is_closed());
        while whole_file && relays.len() >= REQUESTS_PER_FILE {
            relays.remove(0);
        }
        relays.push(Relay { item: item.to_string(), _cancel: cancel, feed: None });
        cancelled
    }

    /// Lets later requests of `item` use `feed`, which belongs to the last one that began.
    fn attach(&self, tv: IpAddr, item: &str, feed: &Arc<Feed>) {
        let mut active = self.active.lock().expect("relay lock");
        let relays = active.entry(tv).or_default();
        if let Some(relay) = relays.iter_mut().rev().find(|r| r.item == item && r.feed.is_none()) {
            relay.feed = Some(feed.clone());
        }
    }

    fn feeds(&self, tv: IpAddr, item: &str) -> Vec<Arc<Feed>> {
        let active = self.active.lock().expect("relay lock");
        let relays = active.get(&tv).into_iter().flatten();
        relays
            .filter(|r| r.item == item && !r._cancel.is_closed())
            .filter_map(|r| r.feed.clone())
            .collect()
    }

    /// Whether the TV is still reading, or asking for, another part of the file `feed` is from.
    fn has_company(&self, tv: IpAddr, feed: &Arc<Feed>) -> bool {
        let active = self.active.lock().expect("relay lock");
        active.get(&tv).into_iter().flatten().any(|r| {
            !r._cancel.is_closed()
                && r.feed.as_ref().map_or(true, |f| !Arc::ptr_eq(f, feed) && f.is_being_read())
        })
    }

    /// Ends every request of `tv` but the last one, for accounts that allow a single connection.
    pub fn keep_latest(&self, tv: IpAddr) {
        let mut active = self.active.lock().expect("relay lock");
        if let Some(relays) = active.get_mut(&tv) {
            let older = relays.len().saturating_sub(1);
            relays.drain(..older);
        }
    }

    /// Tells a provider that is out of reach from a video the TV cannot play.
    pub fn note(&self, item: &str, reached: bool) {
        let mut unreached = self.unreached.lock().expect("unreached lock");
        if reached {
            unreached.remove(item);
        } else {
            unreached.insert(item.to_string());
        }
    }

    pub fn was_reached(&self, item: &str) -> bool {
        !self.unreached.lock().expect("unreached lock").contains(item)
    }

    /// Where `url` led to a moment ago, which spares a seek the provider's chain of redirects.
    pub fn known_address(&self, url: &str) -> Option<String> {
        let addresses = self.addresses.lock().expect("address lock");
        let (address, since) = addresses.get(url)?;
        (since.elapsed() < ADDRESS_LIFETIME).then(|| address.clone())
    }

    pub fn remember_address(&self, url: &str, address: &str) {
        let mut addresses = self.addresses.lock().expect("address lock");
        if addresses.len() >= MAX_ADDRESSES {
            addresses.clear();
        }
        addresses.insert(url.to_string(), (address.to_string(), Instant::now()));
    }

    pub fn forget_address(&self, url: &str) {
        self.addresses.lock().expect("address lock").remove(url);
    }
}

/// What it takes to ask the provider again for the rest of a video.
pub struct Source {
    pub tv: IpAddr,
    pub item: String,
    pub url: String,
    pub user_agent: Option<String>,
}

/// The bytes still missing of a video whose size is known.
struct Remaining {
    next: u64,
    last: u64,
}

impl Remaining {
    /// None when the provider did not say what it is sending, as with live channels.
    fn of(upstream: &reqwest::Response) -> Option<Self> {
        let headers = upstream.headers();
        if upstream.status() == StatusCode::PARTIAL_CONTENT {
            let (next, last) = content_range(headers)?;
            return Some(Self { next, last });
        }
        let seekable = headers.get(header::ACCEPT_RANGES).is_some_and(|v| v == "bytes");
        let length = upstream.content_length().filter(|_| seekable)?;
        Some(Self { next: 0, last: length.checked_sub(1)? })
    }

    fn is_empty(&self) -> bool {
        self.next > self.last
    }
}

fn content_range(headers: &HeaderMap) -> Option<(u64, u64)> {
    let value = headers.get(header::CONTENT_RANGE)?.to_str().ok()?;
    let (range, _) = value.strip_prefix("bytes ")?.split_once('/')?;
    let (first, last) = range.split_once('-')?;
    Some((first.parse().ok()?, last.parse().ok()?))
}

/// The part of a video the phone holds: a little of what the TV already read and what comes next.
struct Feed {
    held: Mutex<Held>,
    /// Told about every change, by both the side that fills and the side that reads.
    changed: watch::Sender<()>,
    /// Size of the whole file. None when it cannot be read from the middle, as with live channels.
    total: Option<u64>,
    content_type: Option<HeaderValue>,
}

struct Held {
    /// Each chunk with the position it starts at.
    chunks: VecDeque<(u64, bytes::Bytes)>,
    first: u64,
    end: u64,
    read: u64,
    /// When the TV closed the request, or None while it is reading.
    left: Option<Instant>,
    finished: Option<Result<(), ErrorKind>>,
}

impl Feed {
    fn new(start: u64, total: Option<u64>, content_type: Option<HeaderValue>) -> Arc<Self> {
        let held = Held {
            chunks: VecDeque::new(),
            first: start,
            end: start,
            read: start,
            left: None,
            finished: None,
        };
        Arc::new(Self { held: Mutex::new(held), changed: watch::Sender::new(()), total, content_type })
    }

    fn held(&self) -> std::sync::MutexGuard<'_, Held> {
        self.held.lock().expect("feed lock")
    }

    fn holds(&self, position: u64) -> bool {
        let held = self.held();
        (held.first..=held.end).contains(&position)
    }

    fn is_being_read(&self) -> bool {
        self.held().left.is_none()
    }

    fn push(&self, chunk: bytes::Bytes) {
        let mut held = self.held();
        let start = held.end;
        held.end += chunk.len() as u64;
        held.chunks.push_back((start, chunk));
        drop(held);
        self.changed.send_replace(());
    }

    fn finish(&self, result: Result<(), ErrorKind>) {
        self.held().finished.get_or_insert(result);
        self.changed.send_replace(());
    }

    async fn room(&self) {
        let mut changed = self.changed.subscribe();
        loop {
            changed.borrow_and_update();
            {
                let held = self.held();
                if held.end - held.read < READ_AHEAD {
                    return;
                }
            }
            let _ = changed.changed().await;
        }
    }

    /// Resolves once nobody is going to read this any more.
    async fn abandoned(self: &Arc<Self>, relays: &Relays, tv: IpAddr) {
        let linger = if self.total.is_some() { LINGER } else { Duration::ZERO };
        let mut changed = self.changed.subscribe();
        loop {
            changed.borrow_and_update();
            let left = self.held().left;
            let wait = match left.map(|since| linger.saturating_sub(since.elapsed())) {
                None => {
                    let _ = changed.changed().await;
                    continue;
                }
                Some(Duration::ZERO) if linger.is_zero() || !relays.has_company(tv, self) => return,
                Some(wait) => wait.max(Duration::from_millis(500)),
            };
            let _ = tokio::time::timeout(wait, changed.changed()).await;
        }
    }

    /// Starts reading at `position` if it is held and no one else is reading.
    fn claim(self: &Arc<Self>, position: u64) -> Option<Reader> {
        let mut held = self.held();
        let is_held = held.first <= position
            && (position < held.end || position == held.end && held.finished.is_none());
        if held.left.is_none() || !is_held || matches!(held.finished, Some(Err(_))) {
            return None;
        }
        held.left = None;
        held.read = position;
        drop(held);
        self.changed.send_replace(());
        Some(Reader { feed: self.clone(), position })
    }
}

/// The TV's side of a [`Feed`]; dropping it means the TV closed the request.
struct Reader {
    feed: Arc<Feed>,
    position: u64,
}

impl Reader {
    async fn next(&mut self) -> Option<Result<bytes::Bytes, std::io::Error>> {
        let mut changed = self.feed.changed.subscribe();
        loop {
            changed.borrow_and_update();
            {
                let mut held = self.feed.held();
                if self.position < held.end {
                    let index = held.chunks.partition_point(|(start, _)| *start <= self.position) - 1;
                    let (start, chunk) = &held.chunks[index];
                    let part = chunk.slice((self.position - start) as usize..);
                    self.position += part.len() as u64;
                    held.read = self.position;
                    let keep = if self.feed.total.is_some() { KEEP_BEHIND } else { 0 };
                    while held.chunks.front().is_some_and(|(start, chunk)| {
                        start + chunk.len() as u64 + keep <= self.position
                    }) {
                        held.chunks.pop_front();
                    }
                    held.first = held.chunks.front().map_or(held.end, |(start, _)| *start);
                    drop(held);
                    self.feed.changed.send_replace(());
                    return Some(Ok(part));
                }
                match held.finished {
                    Some(Ok(())) => return None,
                    Some(Err(kind)) => return Some(Err(kind.into())),
                    None => {}
                }
            }
            let _ = changed.changed().await;
        }
    }

    fn into_body(self) -> Body {
        Body::from_stream(futures_util::stream::unfold(self, |mut reader| async move {
            reader.next().await.map(|chunk| (chunk, reader))
        }))
    }
}

impl Drop for Reader {
    fn drop(&mut self) {
        self.feed.held().left = Some(Instant::now());
        self.feed.changed.send_replace(());
    }
}

/// Where a request for everything from some point on starts. None for any other kind of range.
fn open_range(headers: &HeaderMap) -> Option<u64> {
    let Some(range) = headers.get(header::RANGE) else { return Some(0) };
    range.to_str().ok()?.strip_prefix("bytes=")?.strip_suffix('-')?.parse().ok()
}

/// Answers with what a previous request already brought, sparing the provider's waiting time.
pub async fn resume(
    state: &AppState,
    tv: IpAddr,
    item: &str,
    headers: &HeaderMap,
) -> Option<Response> {
    let position = open_range(headers)?;
    let deadline = Instant::now() + HAND_OVER;
    loop {
        let feeds = state.relays.feeds(tv, item);
        let candidates: Vec<_> = feeds
            .iter()
            .filter(|f| f.total.is_some())
            .filter(|f| f.holds(position))
            .collect();
        for feed in &candidates {
            let (Some(total), Some(reader)) = (feed.total, feed.claim(position)) else { continue };
            let mut response = Response::builder()
                .header(header::ACCESS_CONTROL_ALLOW_ORIGIN, "*")
                .header(header::ACCEPT_RANGES, "bytes")
                .header(header::CONTENT_LENGTH, total - position);
            if headers.contains_key(header::RANGE) {
                let range = format!("bytes {position}-{}/{total}", total - 1);
                response = response
                    .status(StatusCode::PARTIAL_CONTENT)
                    .header(header::CONTENT_RANGE, range);
            }
            if let Some(content_type) = &feed.content_type {
                response = response.header(header::CONTENT_TYPE, content_type);
            }
            return response.body(reader.into_body()).ok();
        }
        if candidates.is_empty() || Instant::now() >= deadline {
            return None;
        }
        tokio::time::sleep(Duration::from_millis(30)).await;
    }
}

/// Hands `upstream` over, reading up to [`READ_AHEAD`] more than the TV asked for so far, and
/// asks for the rest when the provider drops or stalls: the TV only sees a video that goes on.
///
/// It runs on its own so that a TV that stopped reading cannot keep the provider's connection open
/// once the request was replaced.
pub fn body(
    state: Arc<AppState>,
    upstream: reqwest::Response,
    mut cancelled: oneshot::Receiver<()>,
    source: Source,
) -> Body {
    let remaining = Remaining::of(&upstream);
    // Only what goes to the end of the file can stand in for a later request.
    let total = remaining.as_ref().map(|r| r.last + 1).filter(|total| {
        upstream.status() != StatusCode::PARTIAL_CONTENT
            || file_size(upstream.headers()) == Some(*total)
    });
    let start = remaining.as_ref().map_or(0, |r| r.next);
    let feed = Feed::new(start, total, upstream.headers().get(header::CONTENT_TYPE).cloned());
    if total.is_some() {
        state.relays.attach(source.tv, &source.item, &feed);
    }
    let reader = Reader { feed: feed.clone(), position: start };
    tokio::spawn(async move {
        let fill = async {
            feed.finish(fill(&state, &feed, upstream, remaining, &source).await);
            std::future::pending::<()>().await
        };
        tokio::select! {
            _ = &mut cancelled => {}
            _ = feed.abandoned(&state.relays, source.tv) => {}
            _ = fill => {}
        }
        feed.finish(Err(ErrorKind::ConnectionAborted));
    });
    reader.into_body()
}

async fn fill(
    state: &AppState,
    feed: &Feed,
    upstream: reqwest::Response,
    mut remaining: Option<Remaining>,
    source: &Source,
) -> Result<(), ErrorKind> {
    let mut chunks: BoxStream<'static, reqwest::Result<bytes::Bytes>> =
        upstream.bytes_stream().boxed();
    let mut failures = 0;
    let mut is_flowing = false;
    loop {
        feed.room().await;
        let patience = match (is_flowing, &remaining) {
            (false, _) => FIRST_BYTE_LIMIT,
            (true, Some(_)) => STALL_LIMIT,
            (true, None) => LIVE_STALL_LIMIT,
        };
        let next = tokio::time::timeout(patience, chunks.next()).await;
        if let Ok(Some(Ok(chunk))) = next {
            failures = 0;
            if !is_flowing {
                is_flowing = true;
                state.relays.note(&source.item, true);
            }
            // Watching a long video makes no other request, and still is using TV mode.
            state.access.touch();
            if let Some(remaining) = remaining.as_mut() {
                remaining.next += chunk.len() as u64;
            }
            if !chunk.is_empty() {
                feed.push(chunk);
            }
            continue;
        }
        let Some(remaining) = remaining.as_ref().filter(|r| !r.is_empty()) else {
            return match next {
                Ok(Some(Err(_))) => Err(ErrorKind::ConnectionAborted),
                Ok(_) => Ok(()),
                // A silent live channel: only the page can start it over.
                Err(_) => {
                    state.relays.note(&source.item, false);
                    Err(ErrorKind::TimedOut)
                }
            };
        };
        // Closed before asking again, as many accounts allow a single connection.
        drop(std::mem::replace(&mut chunks, futures_util::stream::empty().boxed()));
        loop {
            failures += 1;
            if failures > MAX_RECONNECTIONS {
                state.relays.note(&source.item, false);
                return Err(ErrorKind::ConnectionAborted);
            }
            if let Some(rest) = open_rest(state, source, remaining).await {
                chunks = rest.bytes_stream().boxed();
                is_flowing = false;
                break;
            }
            tokio::time::sleep(Duration::from_secs(failures)).await;
        }
    }
}

/// Size of the whole file, from the end of `Content-Range`.
fn file_size(headers: &HeaderMap) -> Option<u64> {
    let value = headers.get(header::CONTENT_RANGE)?.to_str().ok()?;
    value.rsplit_once('/')?.1.parse().ok()
}

async fn open_rest(
    state: &AppState,
    source: &Source,
    remaining: &Remaining,
) -> Option<reqwest::Response> {
    let mut headers = HeaderMap::new();
    let range = format!("bytes={}-{}", remaining.next, remaining.last);
    headers.insert(header::RANGE, range.parse().ok()?);
    let agent = source.user_agent.as_deref();
    let response = open_patiently(state, &source.url, agent, &headers, || {}).await?;
    // Anything else would splice the wrong part into the video.
    let continues = response.status() == StatusCode::PARTIAL_CONTENT
        && content_range(response.headers()).is_some_and(|(first, _)| first == remaining.next);
    continues.then_some(response)
}
