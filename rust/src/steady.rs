//! Keeps a live channel flowing evenly to the phone's own player and to the TV.
//!
//! The player follows the times written in the broadcast. When a piece of it is lost, or the provider
//! switches source, those times jump: the sound leaps ahead, and the pictures already stored are rushed
//! through to catch up with it. Here the times are joined again, so that a lost piece is only a cut. A
//! connection that drops is opened again and joined where it stopped, while the player shows what it
//! has stored.

use std::collections::HashMap;
use std::future::Future;
use std::io;
use std::pin::Pin;
use std::time::{Duration, Instant};

use bytes::Bytes;
use futures_util::{stream, Stream};
use reqwest::Response;

use crate::cast::feed::{silence, Packets, PACKET};

/// Broadcast times count 90 000 per second.
const SECOND: i64 = 90_000;
const WRAP: i64 = 1 << 33;
/// How far from its rhythm a time may be. The player notices 200 ms.
const TOLERANCE: i64 = SECOND * 150 / 1000;
/// Providers begin a new connection with something already sent.
const REPEATED: i64 = 60 * SECOND;
/// How long to look for the place where the last connection stopped, and then for a whole picture.
const SEARCH: Duration = Duration::from_secs(4);
/// About a second of a Full HD channel.
const MAX_HELD: usize = 8_000 * PACKET;

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Video,
    Audio,
}

struct Track {
    kind: Kind,
    last: Option<i64>,
    before: Option<i64>,
    /// The usual time between two units.
    gap: i64,
    /// What is missing of the current unit. Video does not tell.
    left: Option<i64>,
    /// While joining: whether the current unit goes to the player.
    passes: bool,
}

impl Track {
    fn new(kind: Kind) -> Self {
        Track { kind, last: None, before: None, gap: 0, left: None, passes: true }
    }

    /// How far `time` is from where this track should be by now.
    fn excess(&self, time: i64) -> i64 {
        match self.last {
            Some(last) if self.gap > 0 => since(last, time) - self.gap,
            Some(last) if since(last, time).abs() > SECOND => since(last, time),
            _ => 0,
        }
    }

    fn is_jump(&self, excess: i64) -> bool {
        excess.abs() > TOLERANCE + self.gap
    }

    fn note(&mut self, time: i64, jumped: bool) {
        if let Some(last) = self.last.filter(|_| !jumped) {
            self.gap = since(last, time).max(self.gap - self.gap / 8);
        }
        self.before = self.last;
        self.last = Some(time);
    }
}

#[derive(Default)]
struct Counter {
    last: u8,
    add: u8,
    /// Something was left out: the player must drop the unit it was putting together.
    broken: bool,
}

enum Joining {
    /// Leaving out what the player already has.
    Repeated(Option<Instant>),
    /// It does not continue: starting from a whole picture.
    Picture(Instant),
}

/// What waits for the other track to say whether it jumped too.
struct Held {
    pid: u16,
    excess: i64,
    from: i64,
    packets: Vec<u8>,
}

#[derive(Default)]
pub struct Timeline {
    pmt: Option<u16>,
    tracks: HashMap<u16, Track>,
    counters: HashMap<u16, Counter>,
    offset: i64,
    held: Option<Held>,
    joining: Option<Joining>,
    marks_pictures: bool,
}

impl Timeline {
    /// `packets` are whole ones.
    pub fn pass(&mut self, packets: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(packets.len());
        for packet in packets.chunks_exact(PACKET) {
            self.packet(packet, &mut out);
        }
        out
    }

    /// What comes next is from a new connection.
    pub fn reconnected(&mut self) -> Vec<u8> {
        let mut out = Vec::new();
        self.release(&mut out);
        for track in self.tracks.values_mut() {
            // A unit cut in the middle is asked for again.
            if track.left.is_none_or(|left| left > 0) {
                track.last = track.before;
            }
            track.passes = false;
        }
        self.counters.values_mut().for_each(|c| c.broken = true);
        self.joining = (!self.tracks.is_empty()).then_some(Joining::Repeated(None));
        out
    }

    fn packet(&mut self, p: &[u8], out: &mut Vec<u8>) {
        let pid = pid_of(p);
        let body = payload(p);
        if starts_unit(p) {
            if pid == 0 {
                self.pmt = body.and_then(|b| program_map_pid(&p[b..])).or(self.pmt);
            } else if Some(pid) == self.pmt {
                body.map(|b| tracks_of(&p[b..])).into_iter().flatten().for_each(|(pid, kind)| {
                    self.tracks.entry(pid).or_insert_with(|| Track::new(kind));
                });
            }
        }
        if !self.tracks.contains_key(&pid) || p[3] & 0xC0 != 0 {
            return self.send(p, out);
        }
        let time = times_of(p).map(|t| t.decoded);
        let is_picture = is_random_access(p);
        self.marks_pictures |= is_picture && self.tracks[&pid].kind == Kind::Video;
        if self.joining.is_some() && !self.joins(pid, time, is_picture) {
            self.counters.entry(pid).or_default().broken = true;
            return;
        }
        self.count_left(pid, p, body);
        let is_settled = time.is_some_and(|time| self.follow(pid, time));
        self.send(p, out);
        if is_settled {
            self.release(out);
        }
    }

    /// Finds out whether `time` jumped, and moves the clock once sound and picture agree. A pause in only
    /// one of them is part of the channel, and joining it would leave the other out of step.
    ///
    /// Returns whether what was held may go on.
    fn follow(&mut self, pid: u16, time: i64) -> bool {
        let track = &self.tracks[&pid];
        let (kind, excess) = (track.kind, track.excess(time));
        let jumped = track.is_jump(excess);
        let is_alone = !self.tracks.iter().any(|(_, t)| t.kind != kind && t.last.is_some());
        let is_settled = match &self.held {
            Some(held) if held.pid != pid && self.tracks[&held.pid].kind != kind => {
                if excess.signum() == held.excess.signum() && excess.abs() > TOLERANCE / 2 {
                    // The smallest of the two, so that neither goes back over what was sent.
                    self.offset -= excess.min(held.excess);
                }
                true
            }
            Some(held) => held.pid == pid && since(held.from, time) > SECOND,
            None if !jumped => false,
            None if is_alone => {
                self.offset -= excess;
                false
            }
            None => {
                self.held = Some(Held { pid, excess, from: time, packets: Vec::new() });
                false
            }
        };
        if let Some(track) = self.tracks.get_mut(&pid) {
            track.note(time, jumped);
        }
        is_settled
    }

    /// Whether this packet goes to the player after a new connection.
    fn joins(&mut self, pid: u16, time: Option<i64>, is_picture: bool) -> bool {
        let Some(time) = time else { return self.tracks[&pid].passes };
        let has_video = self.tracks.values().any(|t| t.kind == Kind::Video && t.last.is_some());
        let track = &self.tracks[&pid];
        if let Some(Joining::Repeated(from)) = &mut self.joining {
            // Opening the connection may have taken long.
            let from = *from.get_or_insert_with(Instant::now);
            let distance = track.last.map_or(1, |last| since(last, time));
            let is_repeated = distance <= 0 && distance > -REPEATED;
            let is_next = distance > 0 && !track.is_jump(track.excess(time));
            if is_next || is_repeated && from.elapsed() < SEARCH {
                if let Some(track) = self.tracks.get_mut(&pid) {
                    track.passes = is_next;
                }
                if self.tracks.values().all(|t| t.passes || t.last.is_none()) {
                    self.joining = None;
                }
                return is_next;
            }
            self.tracks.values_mut().for_each(|t| t.passes = false);
            self.joining = Some(Joining::Picture(Instant::now()));
        }
        let Some(Joining::Picture(from)) = self.joining else { return true };
        let is_video = self.tracks[&pid].kind == Kind::Video;
        let begins = !has_video
            || is_video && (is_picture || !self.marks_pictures)
            || from.elapsed() > SEARCH;
        if begins {
            // The others begin at their next unit.
            self.joining = None;
            self.tracks.values_mut().for_each(|t| t.passes = true);
        }
        begins
    }

    fn count_left(&mut self, pid: u16, p: &[u8], body: Option<usize>) {
        let (Some(body), Some(track)) = (body, self.tracks.get_mut(&pid)) else { return };
        let size = (PACKET - body) as i64;
        if starts_unit(p) {
            let said = p.get(body + 4..body + 6).map_or(0, |b| i64::from(u16::from_be_bytes([b[0], b[1]])));
            track.left = (said > 0).then_some(said + 6 - size);
        } else if let Some(left) = &mut track.left {
            *left -= size;
        }
    }

    fn send(&mut self, p: &[u8], out: &mut Vec<u8>) {
        if let Some(held) = &mut self.held {
            held.packets.extend_from_slice(p);
            if held.packets.len() >= MAX_HELD {
                self.release(out);
            }
            return;
        }
        let at = out.len();
        out.extend_from_slice(p);
        self.rewrite(&mut out[at..]);
    }

    fn release(&mut self, out: &mut Vec<u8>) {
        let Some(held) = self.held.take() else { return };
        for packet in held.packets.chunks_exact(PACKET) {
            self.send(packet, out);
        }
    }

    fn rewrite(&mut self, p: &mut [u8]) {
        let pid = pid_of(p);
        if pid == 0x1FFF {
            return;
        }
        let counter = self.counters.entry(pid).or_default();
        let number = p[3] & 0x0F;
        if p[3] & 0x10 != 0 {
            if std::mem::take(&mut counter.broken) {
                counter.add = (counter.last + 2).wrapping_sub(number) & 0x0F;
            }
            counter.last = (number + counter.add) & 0x0F;
        }
        p[3] = p[3] & 0xF0 | (number + counter.add) & 0x0F;
        if self.offset == 0 {
            return;
        }
        if p[3] & 0x20 != 0 && p[4] >= 7 && p[5] & 0x10 != 0 {
            let base = i64::from(u32::from_be_bytes([p[6], p[7], p[8], p[9]])) << 1 | i64::from(p[10] >> 7);
            let base = (base + self.offset).rem_euclid(WRAP);
            p[6..10].copy_from_slice(&((base >> 1) as u32).to_be_bytes());
            p[10] = p[10] & 0x7F | ((base & 1) as u8) << 7;
        }
        if let Some(times) = times_of(p) {
            for at in times.places.into_iter().flatten() {
                let time = (read_time(&p[at..]) + self.offset).rem_euclid(WRAP);
                write_time(&mut p[at..], time);
            }
        }
    }
}

/// From `a` to `b`, either way around the end of the count.
fn since(a: i64, b: i64) -> i64 {
    (b - a + WRAP / 2).rem_euclid(WRAP) - WRAP / 2
}

fn pid_of(p: &[u8]) -> u16 {
    u16::from_be_bytes([p[1] & 0x1F, p[2]])
}

fn starts_unit(p: &[u8]) -> bool {
    p[1] & 0x40 != 0
}

fn is_random_access(p: &[u8]) -> bool {
    p[3] & 0x20 != 0 && p[4] > 0 && p[5] & 0x40 != 0
}

fn payload(p: &[u8]) -> Option<usize> {
    let at = if p[3] & 0x20 != 0 { 5 + p[4] as usize } else { 4 };
    (p[3] & 0x10 != 0 && at < PACKET).then_some(at)
}

struct Times {
    decoded: i64,
    /// Where each time is written.
    places: [Option<usize>; 2],
}

fn times_of(p: &[u8]) -> Option<Times> {
    if !starts_unit(p) || p[3] & 0xC0 != 0 {
        return None;
    }
    let at = payload(p)?;
    let head = p.get(at..at + 9)?;
    let is_timed = matches!(head[3], 0xBD | 0xC0..=0xEF | 0xFD);
    if head[..3] != [0, 0, 1] || !is_timed || head[6] & 0xC0 != 0x80 || head[7] & 0x80 == 0 {
        return None;
    }
    let shown = at + 9;
    let decoded = (head[7] & 0x40 != 0).then_some(at + 14);
    let last = decoded.unwrap_or(shown);
    (last + 5 <= PACKET).then(|| Times { decoded: read_time(&p[last..]), places: [Some(shown), decoded] })
}

fn read_time(b: &[u8]) -> i64 {
    let b = |i: usize| i64::from(b[i]);
    (b(0) >> 1 & 7) << 30 | b(1) << 22 | (b(2) >> 1) << 15 | b(3) << 7 | b(4) >> 1
}

fn write_time(b: &mut [u8], time: i64) {
    b[0] = b[0] & 0xF1 | ((time >> 30 & 7) as u8) << 1;
    b[1] = (time >> 22) as u8;
    b[2] = ((time >> 15) as u8) << 1 | 1;
    b[3] = (time >> 7) as u8;
    b[4] = (time as u8) << 1 | 1;
}

/// The part of a table after its pointer, up to its checksum.
fn table(b: &[u8], id: u8) -> Option<&[u8]> {
    let b = b.get(1 + *b.first()? as usize..)?;
    if *b.first()? != id {
        return None;
    }
    let size = usize::from(u16::from_be_bytes([b.get(1)? & 0x0F, *b.get(2)?]));
    b.get(..b.len().min((3 + size).checked_sub(4)?))
}

fn program_map_pid(b: &[u8]) -> Option<u16> {
    table(b, 0)?.get(8..)?.chunks_exact(4).find(|c| c[..2] != [0, 0]).map(|c| u16::from_be_bytes([c[2] & 0x1F, c[3]]))
}

fn tracks_of(b: &[u8]) -> Vec<(u16, Kind)> {
    let mut found = Vec::new();
    let Some(b) = table(b, 2).filter(|b| b.len() >= 12) else { return found };
    let mut at = 12 + usize::from(u16::from_be_bytes([b[10] & 0x0F, b[11]]));
    while let Some(entry) = b.get(at..at + 5) {
        let size = usize::from(u16::from_be_bytes([entry[3] & 0x0F, entry[4]]));
        let about = b.get(at + 5..b.len().min(at + 5 + size)).unwrap_or(&[]);
        let kind = match entry[0] {
            0x01 | 0x02 | 0x10 | 0x1B | 0x24 | 0x42 | 0xD2 | 0xEA => Some(Kind::Video),
            0x03 | 0x04 | 0x0F | 0x11 | 0x81 | 0x87 => Some(Kind::Audio),
            // Private data may be subtitles, which come when they come.
            0x06 if is_audio(about) => Some(Kind::Audio),
            _ => None,
        };
        found.extend(kind.map(|kind| (u16::from_be_bytes([entry[1] & 0x1F, entry[2]]), kind)));
        at += 5 + size;
    }
    found
}

/// AC-3, E-AC-3, DTS and AAC as European broadcasts announce them.
fn is_audio(mut about: &[u8]) -> bool {
    while let [tag, size, rest @ ..] = about {
        if matches!(tag, 0x6A | 0x7A | 0x7B | 0x7C) || *tag == 0x05 && (rest.starts_with(b"AC-3") || rest.starts_with(b"EAC3")) {
            return true;
        }
        about = rest.get(usize::from(*size)..).unwrap_or(&[]);
    }
    false
}

/// While nothing comes, this often the player is told that the channel goes on.
const QUIET: Duration = Duration::from_secs(2);
/// A connection this silent is not coming back. Healthy providers were seen sending a channel in
/// bursts, with up to 10 s between them.
pub const STALLED: Duration = Duration::from_secs(15);
/// Without anything new for this long, the player reports it.
const OFF_AIR: Duration = Duration::from_secs(35);
/// Channels off the air are often answered with a few seconds of black.
const SHORT: Duration = Duration::from_secs(15);
const MAX_SHORT: u32 = 3;

type Opening = Pin<Box<dyn Future<Output = Option<(Response, Option<Bytes>)>> + Send>>;

enum Link {
    Open(Response, Option<Bytes>),
    Opening(Opening),
}

struct Channel<F> {
    open: F,
    link: Link,
    packets: Packets,
    line: Timeline,
    /// When this connection began.
    since: Instant,
    /// How long the player has been without anything new.
    waited: Duration,
    short: u32,
    is_first: bool,
}

/// Whether `first` begins a broadcast that has no end.
pub fn is_live(upstream: &Response, first: &[u8]) -> bool {
    upstream.status() == reqwest::StatusCode::OK
        && upstream.content_length().is_none()
        && first.first() == Some(&0x47)
        && first.get(PACKET).is_none_or(|b| *b == 0x47)
}

/// The channel as one even stream. `open` asks the provider for it again; dropping the stream closes
/// the provider's connection.
pub fn channel<F>(upstream: Response, first: Bytes, open: F) -> impl Stream<Item = io::Result<Bytes>> + Send
where
    F: Fn() -> Opening + Send + 'static,
{
    let channel = Channel {
        open,
        link: Link::Open(upstream, Some(first)),
        packets: Packets::default(),
        line: Timeline::default(),
        since: Instant::now(),
        waited: Duration::ZERO,
        short: 0,
        is_first: true,
    };
    stream::unfold(Some(channel), |channel| async move {
        let mut channel = channel?;
        match channel.next().await {
            Some(Ok(chunk)) => Some((Ok(chunk), Some(channel))),
            Some(Err(e)) => Some((Err(e), None)),
            None => None,
        }
    })
}

impl<F: Fn() -> Opening> Channel<F> {
    async fn next(&mut self) -> Option<io::Result<Bytes>> {
        // The player may have been paused: only the time spent waiting here counts.
        let quiet = Instant::now();
        loop {
            let left = QUIET.saturating_sub(quiet.elapsed());
            match &mut self.link {
                Link::Open(upstream, first) => {
                    let answer = match first.take() {
                        Some(chunk) => Ok(Ok(Some(chunk))),
                        None => tokio::time::timeout(left, upstream.chunk()).await,
                    };
                    match answer {
                        Ok(Ok(Some(chunk))) => {
                            self.waited = Duration::ZERO;
                            let whole = self.packets.whole(&chunk);
                            let out = self.line.pass(&whole);
                            if !out.is_empty() {
                                return Some(Ok(out.into()));
                            }
                        }
                        Ok(end) => {
                            let is_over = matches!(end, Ok(None));
                            if let Some(rest) = self.lost(is_over)? {
                                return Some(Ok(rest));
                            }
                        }
                        Err(_) => {
                            self.waited += quiet.elapsed();
                            if self.waited >= STALLED {
                                if let Some(rest) = self.lost(false)? {
                                    return Some(Ok(rest));
                                }
                            }
                            return Some(Ok(silence().into()));
                        }
                    }
                }
                Link::Opening(opening) => match tokio::time::timeout(left, opening).await {
                    Ok(Some((upstream, first))) => {
                        self.since = Instant::now();
                        self.link = Link::Open(upstream, first);
                    }
                    Ok(None) => return Some(Err(io::Error::new(io::ErrorKind::NotConnected, "off the air"))),
                    Err(_) => {
                        self.waited += quiet.elapsed();
                        if self.waited >= OFF_AIR {
                            return Some(Err(io::Error::new(io::ErrorKind::TimedOut, "off the air")));
                        }
                        return Some(Ok(silence().into()));
                    }
                },
            }
        }
    }

    /// Asks for the channel again. Nothing when it is over.
    fn lost(&mut self, is_over: bool) -> Option<Option<Bytes>> {
        let is_short = self.since.elapsed() < SHORT;
        self.short = if is_short { self.short + 1 } else { 0 };
        if is_over && is_short && self.is_first || self.short >= MAX_SHORT {
            return None;
        }
        self.is_first = false;
        self.packets.cut();
        let rest = self.line.reconnected();
        // The old connection closes here: many accounts allow a single one.
        self.link = Link::Opening((self.open)());
        Some((!rest.is_empty()).then(|| rest.into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const VIDEO: u16 = 256;
    const SOUND: u16 = 257;
    /// The picture travels this far ahead of its sound.
    const LEAD: i64 = SECOND;

    fn packet(pid: u16, count: u8, starts: bool, body: &[u8], picture: bool) -> Vec<u8> {
        let mut p = vec![0x47, (pid >> 8) as u8 | if starts { 0x40 } else { 0 }, pid as u8, 0x30 | count & 15];
        let room = PACKET - 5 - body.len();
        p.push(room as u8);
        if room > 0 {
            p.push(if picture { 0x40 } else { 0 });
            p.extend(std::iter::repeat(0xFF).take(room - 1));
        }
        p.extend_from_slice(body);
        p
    }

    fn unit(id: u8, time: i64) -> Vec<u8> {
        let mut b = vec![0, 0, 1, id, 0, 0, 0x80, 0x80, 5, 0x21, 0, 1, 0, 1];
        write_time(&mut b[9..], time.rem_euclid(WRAP));
        b.extend([7; 40]);
        let size = (b.len() - 6) as u8;
        if id != 0xE0 {
            b[5] = size;
        }
        b
    }

    fn tables() -> Vec<u8> {
        let pat = [0, 0, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xF0, 0, 0, 0, 0, 0];
        let pmt = [
            0, 2, 0xB0, 23, 0, 1, 0xC1, 0, 0, 0xE1, 0, 0xF0, 0, 0x1B, 0xE1, 0, 0xF0, 0, 0x0F, 0xE1, 1, 0xF0, 0, 0, 0, 0, 0,
        ];
        [packet(0, 0, true, &pat, false), packet(0x1000, 0, true, &pmt, false)].concat()
    }

    /// Frames `from..to` at 25 a second, with a whole picture each second.
    fn broadcast(from: i64, to: i64, base: i64) -> Vec<u8> {
        let mut out = tables();
        for n in from..to {
            let time = base + n * 3_600;
            out.extend(packet(VIDEO, n as u8, true, &unit(0xE0, time + LEAD), n % 25 == 0));
            out.extend(packet(SOUND, n as u8, true, &unit(0xC0, time), false));
        }
        out
    }

    fn times(stream: &[u8], pid: u16) -> Vec<i64> {
        stream.chunks_exact(PACKET).filter(|p| pid_of(p) == pid).filter_map(|p| times_of(p).map(|t| t.decoded)).collect()
    }

    fn assert_even(stream: &[u8], frames: usize) {
        for pid in [VIDEO, SOUND] {
            let times = times(stream, pid);
            assert_eq!(times.len(), frames, "track {pid}");
            assert!(times.windows(2).all(|t| since(t[0], t[1]) == 3_600), "track {pid}: {times:?}");
        }
        let lead = since(times(stream, SOUND)[frames - 1], times(stream, VIDEO)[frames - 1]);
        assert_eq!(lead, LEAD, "sound and picture stay together");
    }

    #[test]
    fn a_healthy_channel_is_left_alone() {
        let stream = broadcast(0, 100, 5 * SECOND);
        assert_eq!(Timeline::default().pass(&stream), stream);
        assert_even(&Timeline::default().pass(&broadcast(0, 100, WRAP - 2 * SECOND)), 100);
    }

    #[test]
    fn a_lost_piece_is_only_a_cut() {
        for lost in [10, 75, 5_000] {
            let mut line = Timeline::default();
            let mut out = line.pass(&broadcast(0, 50, 0));
            out.extend(line.pass(&broadcast(50 + lost, 100 + lost, 0)));
            assert_even(&out, 100);
        }
    }

    #[test]
    fn another_source_goes_on_from_the_last_one() {
        for base in [-3 * SECOND, 700 * SECOND, WRAP / 2 + SECOND] {
            let mut line = Timeline::default();
            let mut out = line.pass(&broadcast(0, 50, 9 * SECOND));
            out.extend(line.pass(&broadcast(50, 100, 9 * SECOND + base)));
            assert_even(&out, 100);
        }
    }

    #[test]
    fn a_pause_in_the_sound_alone_is_kept() {
        let stream: Vec<u8> = broadcast(0, 100, 0)
            .chunks_exact(PACKET)
            .filter(|p| pid_of(p) != SOUND || !(20..60).contains(&(times_of(p).unwrap().decoded / 3_600)))
            .flatten()
            .copied()
            .collect();
        let out = Timeline::default().pass(&stream);
        assert_eq!(times(&out, SOUND), times(&stream, SOUND));
        assert_eq!(times(&out, VIDEO), times(&stream, VIDEO));
    }

    #[test]
    fn a_new_connection_repeats_nothing() {
        let mut line = Timeline::default();
        let mut out = line.pass(&broadcast(0, 60, 0));
        out.extend(line.reconnected());
        out.extend(line.pass(&broadcast(10, 110, 0)));
        // The last picture may have been cut in the middle, so it is sent again.
        let video = times(&out, VIDEO);
        assert_eq!(video[59], video[60]);
        assert_eq!(video.len(), 111);
        let sound = times(&out, SOUND);
        assert_eq!(sound.len(), 110);
        assert!(sound.windows(2).all(|t| t[1] - t[0] == 3_600));
    }

    #[test]
    fn a_new_connection_further_ahead_starts_from_a_whole_picture() {
        let mut line = Timeline::default();
        let before = line.pass(&broadcast(0, 60, 0));
        line.reconnected();
        let after = line.pass(&broadcast(110, 200, 0));
        assert!(is_random_access(after.chunks_exact(PACKET).find(|p| pid_of(p) == VIDEO).unwrap()));
        let (last, next) = (times(&before, SOUND)[59], times(&after, SOUND)[0]);
        assert!((0..=2 * 3_600).contains(&(next - last)), "{last} {next}");
        assert_eq!(times(&after, VIDEO).len(), 75);
    }

    #[test]
    fn packets_after_a_break_are_not_taken_for_repeated_ones() {
        let mut line = Timeline::default();
        let mut out = line.pass(&broadcast(0, 60, 0));
        line.reconnected();
        out.extend(line.pass(&broadcast(10, 110, 0)));
        for pid in [VIDEO, SOUND] {
            let counts: Vec<u8> = out.chunks_exact(PACKET).filter(|p| pid_of(p) == pid).map(|p| p[3] & 15).collect();
            assert!(counts.windows(2).all(|c| c[0] != c[1]));
        }
    }
}
