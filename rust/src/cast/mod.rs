//! Plays on the TV: finds it, commands its own player (DLNA), and hands it the video.
//!
//! The app says what to show. Everything that keeps the TV on the video, whatever happens to the
//! provider or to the network, is decided here.

mod cast;
mod dlna;
pub(crate) mod feed;
mod files;
mod lan;
mod mp4;
mod server;
#[cfg(test)]
mod simulated;

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::{Mutex, MutexGuard};

use once_cell::sync::Lazy;
use tokio::runtime::{Builder, Runtime};

use cast::Cast;
pub use cast::{Event, Report, Video};

const EVERYONE: SocketAddr = SocketAddr::new(std::net::IpAddr::V4(Ipv4Addr::new(239, 255, 255, 250)), 1900);

/// Carries what comes from the providers.
static NET: Lazy<Runtime> =
    Lazy::new(|| Builder::new_multi_thread().worker_threads(2).thread_name("cast-net").enable_all().build().expect("a runtime"));

static CAST: Lazy<Mutex<Option<Cast>>> = Lazy::new(Mutex::default);

fn cast() -> MutexGuard<'static, Option<Cast>> {
    CAST.lock().unwrap_or_else(|e| e.into_inner())
}

fn secret() -> [u8; 16] {
    let mut bytes = [0; 16];
    getrandom::getrandom(&mut bytes).expect("random numbers");
    bytes
}

/// Name and address of each TV of the network. `me` is this phone on the Wi-Fi.
pub fn find(me: Option<Ipv4Addr>) -> Vec<(String, String)> {
    dlna::find(EVERYONE, me).into_iter().map(|tv| (tv.name, tv.location)).collect()
}

/// Ends any other connection.
pub fn connect(location: &str, me: Option<Ipv4Addr>) -> bool {
    let Ok(new) = Cast::connect(location, me) else { return false };
    if let Some(old) = cast().replace(new) {
        old.disconnect();
    }
    true
}

pub fn disconnect() {
    if let Some(old) = cast().take() {
        old.disconnect();
    }
}

pub fn load(video: Video, from_ms: i64, playing: bool) {
    if let Some(c) = &*cast() {
        c.load(video, from_ms, playing);
    }
}

/// What follows the video known as `after`; None when nothing does.
pub fn set_next(after: &str, video: Option<Video>) {
    if let Some(c) = &*cast() {
        c.set_next(after, video);
    }
}

pub fn set_playing(on: bool) {
    if let Some(c) = &*cast() {
        c.set_playing(on);
    }
}

pub fn seek(to_ms: i64) {
    if let Some(c) = &*cast() {
        c.seek(to_ms);
    }
}

pub fn set_volume(volume: i32) {
    if let Some(c) = &*cast() {
        c.set_volume(volume);
    }
}

/// How the TV is, and what happened since the last time. None without a connection.
pub fn report() -> Option<Report> {
    cast().as_ref().map(Cast::report)
}
