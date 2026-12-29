//! What the phone holds of a video: a little of what the TV already read and what comes next.
//!
//! The provider fills it from one side, reconnecting by itself, while the TV reads from the other. A
//! provider that drops or stalls is only noticed once everything held has been played.

use std::collections::VecDeque;
use std::future::Future;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::Duration;

use bytes::Bytes;
use tokio::sync::Notify;
use tokio::task::AbortHandle;

use super::NET;

/// About a minute of a Full HD film. The simulated one is small, and must not fit whole.
const READ_AHEAD: u64 = if cfg!(test) { 700_000 } else { 32 * 1024 * 1024 };
/// TVs read the start of a file, look at its index, and come back to the start.
const KEEP_BEHIND: u64 = if cfg!(test) { 300_000 } else { 4 * 1024 * 1024 };

pub enum Next {
    Data(Bytes),
    /// Nothing new for now.
    Wait,
    /// Nothing more is coming.
    Over,
}

struct Held {
    /// Each chunk with the position it starts at.
    chunks: VecDeque<(u64, Bytes)>,
    first: u64,
    end: u64,
    read: u64,
    over: bool,
}

pub struct Core {
    held: Mutex<Held>,
    changed: Condvar,
    read: Notify,
}

impl Core {
    fn held(&self) -> MutexGuard<'_, Held> {
        self.held.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn push(&self, chunk: Bytes) {
        if chunk.is_empty() {
            return;
        }
        let mut held = self.held();
        let start = held.end;
        held.end += chunk.len() as u64;
        held.chunks.push_back((start, chunk));
        self.changed.notify_all();
    }

    pub fn finish(&self) {
        self.held().over = true;
        self.changed.notify_all();
    }

    /// Resolves while there is room to read further ahead.
    pub async fn room(&self) {
        loop {
            {
                let held = self.held();
                if held.end.saturating_sub(held.read) < READ_AHEAD {
                    return;
                }
            }
            self.read.notified().await;
        }
    }
}

/// Dropping it closes the provider's connection.
pub struct Feed {
    core: Arc<Core>,
    task: AbortHandle,
    stopped: AtomicBool,
}

impl Feed {
    /// `fill` brings the video from `at` on.
    pub fn start<F: Future<Output = ()> + Send + 'static>(at: u64, fill: impl FnOnce(Arc<Core>) -> F) -> Arc<Feed> {
        let held = Held { chunks: VecDeque::new(), first: at, end: at, read: at, over: false };
        let core = Arc::new(Core { held: Mutex::new(held), changed: Condvar::new(), read: Notify::new() });
        let work = fill(core.clone());
        let done = core.clone();
        let task = NET.spawn(async move {
            work.await;
            done.finish();
        });
        Arc::new(Feed { core, task: task.abort_handle(), stopped: AtomicBool::new(false) })
    }

    /// Ends it for whoever is still reading.
    pub fn stop(&self) {
        if !self.is_over() {
            self.stopped.store(true, Ordering::Release);
        }
        self.task.abort();
        self.core.finish();
    }

    /// It ended because its connection was needed elsewhere, not because the video did.
    pub fn was_stopped(&self) -> bool {
        self.stopped.load(Ordering::Acquire)
    }

    /// Nothing more is coming, so the provider's connection is free.
    pub fn is_over(&self) -> bool {
        self.core.held().over
    }

    /// The oldest position still held.
    pub fn first(&self) -> u64 {
        self.core.held().first
    }

    pub fn holds(&self, at: u64) -> bool {
        let held = self.core.held();
        held.first <= at && (at < held.end || at == held.end && !held.over)
    }

    /// Waits up to `patience` for what comes at `at`.
    pub fn next(&self, at: u64, patience: Duration) -> Next {
        let held = self.core.held();
        let (mut held, _) = self
            .core
            .changed
            .wait_timeout_while(held, patience, |h| h.end <= at && !h.over)
            .unwrap_or_else(|e| e.into_inner());
        if at < held.first || held.end <= at {
            return if held.over || at < held.first { Next::Over } else { Next::Wait };
        }
        let index = held.chunks.partition_point(|(start, _)| *start <= at) - 1;
        let (start, chunk) = &held.chunks[index];
        let part = chunk.slice((at - start) as usize..);
        held.read = at + part.len() as u64;
        while held.chunks.front().is_some_and(|(start, c)| start + c.len() as u64 + KEEP_BEHIND <= at) {
            held.chunks.pop_front();
        }
        held.first = held.chunks.front().map_or(held.end, |(start, _)| *start);
        drop(held);
        self.core.read.notify_one();
        Next::Data(part)
    }
}

impl Drop for Feed {
    fn drop(&mut self) {
        self.task.abort();
    }
}

pub const PACKET: usize = 188;

/// Passes on whole MPEG-TS packets only, so that a broadcast cut anywhere can be joined to the next.
#[derive(Default)]
pub struct Packets {
    rest: Vec<u8>,
    found: bool,
}

impl Packets {
    pub fn cut(&mut self) {
        self.rest.clear();
        self.found = false;
    }

    pub fn whole(&mut self, chunk: &[u8]) -> Bytes {
        self.rest.extend_from_slice(chunk);
        if !self.found {
            let begins = |i: &usize| {
                self.rest[*i] == 0x47 && self.rest[i + PACKET] == 0x47 && self.rest[i + 2 * PACKET] == 0x47
            };
            let last = self.rest.len().saturating_sub(2 * PACKET);
            let Some(start) = (0..last).find(begins) else {
                // Not enough to tell yet, or noise.
                let extra = self.rest.len().saturating_sub(4 * PACKET);
                self.rest.drain(..extra);
                return Bytes::new();
            };
            self.rest.drain(..start);
            self.found = true;
        }
        if self.rest.first().is_some_and(|b| *b != 0x47) {
            self.found = false;
            return Bytes::new();
        }
        let size = self.rest.len() / PACKET * PACKET;
        Bytes::from(self.rest.drain(..size).collect::<Vec<_>>())
    }
}

/// Packets that say nothing: every decoder skips them, and the TV sees that the broadcast goes on.
pub fn silence() -> Vec<u8> {
    let mut packet = [0xFF; PACKET];
    packet[..4].copy_from_slice(&[0x47, 0x1F, 0xFF, 0x10]);
    packet.repeat(7)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_broadcast_is_cut_between_packets() {
        let stream: Vec<u8> = (0..20u8).flat_map(|n| std::iter::once(0x47).chain(std::iter::repeat(n).take(PACKET - 1))).collect();
        let mut packets = Packets::default();
        let mut out = Vec::new();
        for chunk in stream[50..3_000].chunks(77) {
            out.extend(packets.whole(chunk));
        }
        assert_eq!(out.len() % PACKET, 0);
        assert_eq!(out[..], stream[PACKET..PACKET + out.len()]);
        packets.cut();
        let after = packets.whole(&stream[100..2_000]);
        assert_eq!(after[0], 0x47);
        assert_eq!(silence().len() % PACKET, 0);
    }
}
