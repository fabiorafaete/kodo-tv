//! Where the provider's addresses led to. Many send a film through several servers before the one that
//! has it, and going through all of them again took seconds of each jump in the video.

use std::collections::HashMap;
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

use once_cell::sync::Lazy;
use reqwest::header::{ACCEPT_RANGES, CONTENT_LENGTH, CONTENT_TYPE};
use reqwest::{Response, StatusCode};

/// These addresses expire. One that stopped working costs a quick refusal, and the provider is asked again.
const LIFETIME: Duration = Duration::from_secs(60 * 60);
const MOST: usize = 32;
/// The one that has the file answers at once. Past this, it is better to ask the provider again.
pub const ANSWER_LIMIT: Duration = Duration::from_secs(4);

/// The phone's own player and the TV share them, as a video often goes from one to the other.
pub static ADDRESSES: Lazy<Addresses> = Lazy::new(Addresses::default);

#[derive(Default)]
pub struct Addresses(Mutex<HashMap<String, (String, Instant)>>);

impl Addresses {
    fn known(&self) -> MutexGuard<'_, HashMap<String, (String, Instant)>> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn get(&self, url: &str) -> Option<String> {
        let known = self.known();
        let (address, since) = known.get(url)?;
        (since.elapsed() < LIFETIME).then(|| address.clone())
    }

    pub fn forget(&self, url: &str) {
        self.known().remove(url);
    }

    /// Keeps where `url` led to, when what is there is a file.
    pub fn remember(&self, url: &str, answer: &Response) {
        let address = answer.url().as_str();
        if address == url || !is_file(answer) {
            return;
        }
        let mut known = self.known();
        if known.len() >= MOST && !known.contains_key(url) {
            let oldest = known.iter().min_by_key(|(_, (_, since))| *since).map(|(url, _)| url.clone());
            oldest.map(|url| known.remove(&url));
        }
        known.insert(url.to_string(), (address.to_string(), Instant::now()));
    }
}

/// Something with a size that can be read from anywhere. Playlists change, and channels never end.
fn is_file(answer: &Response) -> bool {
    let said = |name| answer.headers().get(name).and_then(|v| v.to_str().ok()).unwrap_or("").to_ascii_lowercase();
    let kind = said(CONTENT_TYPE);
    if kind.contains("mpegurl") || kind.starts_with("text/") || kind.contains("json") {
        return false;
    }
    answer.status() == StatusCode::PARTIAL_CONTENT
        || answer.status() == StatusCode::OK && said(ACCEPT_RANGES) == "bytes" && !said(CONTENT_LENGTH).is_empty()
}
