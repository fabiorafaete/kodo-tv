//! What is on the TV and what comes next. The TV leaves only when the person disconnects it: between two
//! videos it waits on the last picture, and after a failure the video comes back to where it was.

use std::collections::{HashMap, VecDeque};
use std::io;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, MutexGuard, RwLock};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use super::dlna::{Doing, DlnaTv, LinkError, Sheet, TvStatus};
use super::files;
use super::lan;
use super::server::{TvFile, TvServer};

const ASK: Duration = Duration::from_secs(1);
const OPENING: Duration = Duration::from_millis(250);
const GATHER: Duration = Duration::from_millis(300);
const SETTLE: Duration = Duration::from_millis(1_500);
const OPEN: Duration = Duration::from_secs(30);
const REFUSED: Duration = Duration::from_secs(4);
const MIN_SEEK_MS: i64 = 3_000;
const INSIST: Duration = Duration::from_secs(5);
const MAX_FAILURES: u32 = 6;
const LOST_ASK: Duration = Duration::from_secs(3);
/// The TV is held this long before the end, on the last picture: it tells the moment in whole seconds, and
/// the order still has to get there.
const HOLD_MS: i64 = 2_500;
/// The next video starts coming in the last minutes of this one.
const AHEAD_MS: i64 = 3 * 60_000;
/// What the remote's "next" leads to leaves the queue this long before a film ends, as TVs go to it alone.
const UNQUEUE_MS: i64 = 15_000;
/// Before this the internet belongs to the video that is starting.
/// The place in the queue is taken this long after the video starts.
const QUEUE_AFTER: Duration = Duration::from_secs(3);
/// Going back to the start twice within this time is asking for the previous video, as in any player: TVs
/// have no other way to say it.
const TWICE: Duration = Duration::from_secs(8);
const CALM: Duration = Duration::from_secs(20);
const NEXT_AGAIN: Duration = Duration::from_secs(60);
const GIVE_UP: Duration = Duration::from_secs(10 * 60);
/// A stop this close to a network failure is because of it.
const RECOVER: Duration = Duration::from_secs(60);
/// The place to go on from is checked for this long: some TVs lose the order while they open the video.
const RESUME: Duration = Duration::from_secs(20);
const RESUME_AGAIN: Duration = Duration::from_secs(3);
const RESTART_MS: i64 = 1_500;
const START_MS: i64 = 4_000;
const MAX_RESUMES: u32 = 3;
const MAX_OVER: usize = 20;
/// A picture that stands still for this long, with the provider delivering, is sent to the TV again.
const STUCK: Duration = Duration::from_secs(45);
const LIVE_STUCK: Duration = Duration::from_secs(20);
/// When the Wi-Fi goes away, the TV may wait forever for a request that no longer exists.
const FORGOTTEN: Duration = Duration::from_secs(8);
/// The same, for a TV that was still opening the video when the Wi-Fi went away.
const BACK: Duration = Duration::from_secs(4);
const MAX_STRAYS: u32 = 3;
/// TVs give up a video paused for some minutes, and cannot go on with it by themselves.
const LONG_PAUSE: Duration = Duration::from_secs(if cfg!(test) { 2 } else { 60 });
pub const END_MS: i64 = 6_000;

/// The TV stays connected after any of these; the app puts them into words.
const UNAVAILABLE: &str = "unavailable";
const NOT_PLAYED: &str = "not_played";
const NOT_FETCHED: &str = "not_fetched";

/// What the app wants on the TV.
#[derive(Debug, Clone, Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct Video {
    /// How the app knows it.
    pub id: String,
    pub title: String,
    pub url: String,
    pub user_agent: Option<String>,
    pub headers: HashMap<String, String>,
    /// Known to be a channel. Otherwise the provider's answer tells.
    pub live: bool,
    /// Where the person had stopped.
    pub resume_ms: i64,
    /// An episode, which gives way to the next one when it ends. After anything else the TV stays where
    /// it is, and only the person goes to the next.
    pub goes_on: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(tag = "kind", rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum Event {
    Ended { id: String },
    Moved { from: String, to: String, ended: bool },
    Trouble { message: String },
    WantsNext { id: String },
    WantsPrevious { id: String },
}

#[derive(Debug, Clone, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct Report {
    pub connected: bool,
    pub name: String,
    pub video_id: String,
    pub playing: bool,
    pub loading: bool,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub volume: i32,
    pub live: bool,
    pub events: Vec<Event>,
}

enum Stop {
    Changed,
    Refused,
    Failed,
}

#[derive(Clone)]
struct Prepared {
    address: String,
    title: String,
    file: Arc<dyn TvFile>,
}

impl Prepared {
    fn sheet(&self) -> Sheet<'_> {
        Sheet { address: &self.address, title: &self.title, mime: self.file.mime(), size: self.file.size(), duration_ms: self.file.duration_ms(), is_live: self.file.is_live() }
    }
}

/// The search for a video, which ends when nobody waits for it.
struct Finding {
    told: mpsc::Receiver<io::Result<Arc<dyn TvFile>>>,
    wanted: Arc<AtomicBool>,
}

impl Drop for Finding {
    fn drop(&mut self) {
        self.wanted.store(false, Ordering::Release);
        while let Ok(found) = self.told.try_recv() {
            let_go(found);
        }
    }
}

/// A video found too late would keep the account's only connection from the one that is wanted now.
fn let_go(found: io::Result<Arc<dyn TvFile>>) {
    if let Ok(file) = found {
        file.halt();
    }
}

struct Next {
    video: Video,
    ready: Prepared,
}

struct Load {
    video: Video,
    from_ms: i64,
    playing: bool,
    again: bool,
    patient: bool,
    had_video: bool,
}

struct State {
    turn: u64,
    closed: bool,
    load: Option<Load>,
    video: Video,
    showing: bool,
    playing: bool,
    loading: bool,
    said_ms: i64,
    said_at: Instant,
    duration_ms: i64,
    volume: i32,
    address: String,
    ordered_at: Option<Instant>,
    seeks: u64,
    events: VecDeque<Event>,

    upcoming: Option<(String, Option<Video>)>,
    next: Option<Next>,
    preparing: Option<(String, Arc<AtomicBool>)>,
    /// The beginning of the next video is already coming.
    warm: bool,
    /// The account allows another connection while this video plays.
    spare: bool,
    live: bool,
    ask_next_at: Instant,
    asked_app_at: Option<Instant>,
    queued: String,
    left_in_queue: bool,
    over: VecDeque<String>,
    strays: u32,
    resume: Option<(i64, Instant, u32)>,
}

impl State {
    fn position(&self) -> i64 {
        if !self.playing || self.loading {
            return self.said_ms;
        }
        let at = self.said_ms + self.said_at.elapsed().as_millis() as i64;
        if self.duration_ms > 0 { at.min(self.duration_ms) } else { at }
    }

    fn say(&mut self, playing: bool, loading: bool, at_ms: i64) {
        (self.playing, self.loading, self.said_ms, self.said_at) = (playing, loading, at_ms, Instant::now());
    }

    fn retire(&mut self, old: String) {
        if old.is_empty() {
            return;
        }
        self.over.push_back(old);
        if self.over.len() > MAX_OVER {
            self.over.pop_front();
        }
    }

    fn forget_address(&mut self) {
        let old = std::mem::take(&mut self.address);
        self.retire(old);
    }

    fn forget_queued(&mut self) {
        let old = std::mem::take(&mut self.queued);
        self.retire(old);
    }

    fn stop_preparing(&mut self) {
        if let Some((_, wanted)) = self.preparing.take() {
            wanted.store(false, Ordering::Release);
        }
    }

    fn rest(&mut self, at_ms: i64) {
        self.showing = false;
        self.seeks += 1;
        self.forget_address();
        self.say(false, false, at_ms);
    }

    fn choose(&mut self, video: Video, from_ms: i64, playing: bool, again: bool, patient: bool) {
        self.turn += 1;
        if self.preparing.as_ref().is_some_and(|(id, _)| *id != video.id) {
            self.stop_preparing();
        }
        if again || self.next.as_ref().is_some_and(|n| n.video.id != video.id) {
            self.next = None;
        }
        self.warm = false;
        self.forget_queued();
        self.forget_address();
        self.upcoming = None;
        self.asked_app_at = None;
        self.resume = None;
        self.seeks += 1;
        self.duration_ms = 0;
        self.live = false;
        self.video = video.clone();
        self.say(playing, playing, from_ms);
        let had_video = self.showing || self.load.as_ref().is_some_and(|l| l.had_video);
        self.showing = playing;
        self.load = Some(Load { video, from_ms, playing, again, patient, had_video });
    }
}

type Order = Box<dyn FnOnce(&DlnaTv) + Send>;

struct Inner {
    name: String,
    location: String,
    link: RwLock<Arc<DlnaTv>>,
    server: TvServer,
    /// The kinds of video this TV says it plays.
    accepted: String,
    /// This phone on the Wi-Fi when it connected.
    me: Option<Ipv4Addr>,
    state: Mutex<State>,
    changed: Condvar,
    sending: Mutex<()>,
    /// This TV does not go to what is in its queue when told to.
    ignores_next: AtomicBool,
}

pub struct Cast {
    inner: Arc<Inner>,
    orders: mpsc::Sender<Order>,
}

impl Cast {
    pub fn connect(location: &str, me: Option<Ipv4Addr>) -> io::Result<Cast> {
        let (tv, link) = DlnaTv::open(location)?.ok_or_else(|| lan::fail("not a TV"))?;
        let accepted = link.accepted();
        let now = Instant::now();
        let inner = Arc::new(Inner {
            name: tv.name,
            location: location.into(),
            link: RwLock::new(Arc::new(link)),
            server: TvServer::start()?,
            accepted,
            me,
            state: Mutex::new(State {
                turn: 0,
                closed: false,
                load: None,
                video: Video::default(),
                showing: false,
                playing: false,
                loading: false,
                said_ms: 0,
                said_at: now,
                duration_ms: 0,
                volume: 0,
                address: String::new(),
                ordered_at: None,
                seeks: 0,
                events: VecDeque::new(),
                upcoming: None,
                next: None,
                preparing: None,
                warm: false,
                spare: false,
                live: false,
                ask_next_at: now,
                asked_app_at: None,
                queued: String::new(),
                left_in_queue: false,
                over: VecDeque::new(),
                strays: 0,
                resume: None,
            }),
            changed: Condvar::new(),
            sending: Mutex::new(()),
            ignores_next: AtomicBool::new(false),
        });
        let (orders, todo) = mpsc::channel::<Order>();
        let me = inner.clone();
        std::thread::spawn(move || {
            for order in todo {
                let _one = me.sending.lock().unwrap_or_else(|e| e.into_inner());
                order(&me.link());
            }
        });
        let me = inner.clone();
        std::thread::spawn(move || me.run());
        let cast = Cast { inner, orders };
        let me = cast.inner.clone();
        cast.order(move |tv| {
            if let Some(v) = tv.volume() {
                me.lock().volume = v;
            }
        });
        Ok(cast)
    }

    pub fn load(&self, video: Video, from_ms: i64, playing: bool) {
        let mut s = self.inner.lock();
        s.strays = 0;
        s.choose(video, from_ms, playing, false, false);
        self.inner.changed.notify_all();
    }

    pub fn set_next(&self, after: &str, video: Option<Video>) {
        let mut s = self.inner.lock();
        let id = |v: &Video| v.id.clone();
        if s.video.id == after && s.next.as_ref().is_some_and(|n| Some(id(&n.video)) != video.as_ref().map(id)) {
            s.next = None;
            s.forget_queued();
            s.ask_next_at = Instant::now();
        }
        s.upcoming = Some((after.into(), video));
    }

    pub fn set_playing(&self, on: bool) {
        let mut s = self.inner.lock();
        if s.video.id.is_empty() || s.closed {
            return;
        }
        let at = s.position();
        if on && !s.showing {
            let video = s.video.clone();
            s.choose(video, at, true, false, false);
            self.inner.changed.notify_all();
            return;
        }
        // A channel does not wait: it is let go, and tuned again.
        if !on && s.live {
            let video = s.video.clone();
            s.choose(video, 0, false, false, false);
            self.inner.changed.notify_all();
            return;
        }
        let loading = s.loading;
        s.say(on, loading, at);
        if !loading {
            s.ordered_at = Some(Instant::now());
            drop(s);
            let me = self.inner.clone();
            self.order(move |tv| {
                let _ = if on { tv.play() } else { tv.pause() };
                me.lock().ordered_at = Some(Instant::now());
            });
        }
    }

    pub fn seek(&self, to_ms: i64) {
        let mut s = self.inner.lock();
        if s.live {
            return;
        }
        let to_ms = if s.duration_ms > 0 { to_ms.clamp(0, s.duration_ms) } else { to_ms.max(0) };
        let (playing, loading) = (s.playing, s.loading);
        s.say(playing, loading, to_ms);
        s.resume = None;
        s.seeks += 1;
        if loading || !s.showing {
            return;
        }
        s.ordered_at = Some(Instant::now());
        let mine = s.seeks;
        drop(s);
        let me = self.inner.clone();
        let orders = self.orders.clone();
        std::thread::spawn(move || {
            std::thread::sleep(GATHER);
            if me.lock().seeks != mine {
                return;
            }
            let _ = orders.send(Box::new(move |tv| {
                let _ = tv.seek(to_ms);
                me.lock().ordered_at = Some(Instant::now());
            }));
        });
    }

    pub fn set_volume(&self, volume: i32) {
        let wanted = volume.clamp(0, 100);
        self.inner.lock().volume = wanted;
        self.order(move |tv| {
            let _ = tv.set_volume(wanted);
        });
    }

    pub fn report(&self) -> Report {
        let mut s = self.inner.lock();
        Report {
            connected: true,
            name: self.inner.name.clone(),
            video_id: s.video.id.clone(),
            playing: s.playing,
            loading: s.loading,
            position_ms: s.position(),
            duration_ms: s.duration_ms,
            volume: s.volume,
            live: s.live,
            events: s.events.drain(..).collect(),
        }
    }

    pub fn disconnect(&self) {
        let mut s = self.inner.lock();
        s.turn += 1;
        s.closed = true;
        s.load = None;
        s.next = None;
        s.stop_preparing();
        s.warm = false;
        self.inner.changed.notify_all();
    }

    fn order(&self, what: impl FnOnce(&DlnaTv) + Send + 'static) {
        let _ = self.orders.send(Box::new(what));
    }
}

impl Inner {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn link(&self) -> Arc<DlnaTv> {
        self.link.read().unwrap_or_else(|e| e.into_inner()).clone()
    }

    fn mine(&self, turn: u64) -> Result<MutexGuard<'_, State>, Stop> {
        let s = self.lock();
        if s.turn == turn { Ok(s) } else { Err(Stop::Changed) }
    }

    fn nap(&self, turn: u64, time: Duration) -> Result<(), Stop> {
        let end = Instant::now() + time;
        let mut s = self.mine(turn)?;
        loop {
            let left = end.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Ok(());
            }
            s = self.changed.wait_timeout(s, left).unwrap_or_else(|e| e.into_inner()).0;
            if s.turn != turn {
                return Err(Stop::Changed);
            }
        }
    }

    fn load_again(&self, turn: u64, from_ms: i64, again: bool, patient: bool) {
        if let Ok(mut s) = self.mine(turn) {
            let video = s.video.clone();
            s.choose(video, from_ms, true, again, patient);
        }
    }

    fn trouble(&self, turn: u64, message: &str) {
        if let Ok(mut s) = self.mine(turn) {
            let at = s.position();
            s.rest(at);
            s.events.push_back(Event::Trouble { message: message.into() });
        } else {
            return;
        }
        self.server.halt();
    }

    fn run(self: Arc<Self>) {
        loop {
            let (load, turn) = {
                let mut s = self.lock();
                loop {
                    if s.closed {
                        break (None, 0);
                    }
                    if let Some(l) = s.load.take() {
                        break (Some(l), s.turn);
                    }
                    s = self.changed.wait(s).unwrap_or_else(|e| e.into_inner());
                }
            };
            let Some(load) = load else { break };
            // Many accounts allow a single connection: the old one closes before the new one opens.
            self.server.halt();
            if !load.playing {
                if load.had_video {
                    let _ = self.hush();
                }
                self.empty_queue();
                continue;
            }
            let again = load.again;
            match self.show_and_follow(turn, load) {
                Ok(()) | Err(Stop::Changed) => {}
                Err(Stop::Refused) => {
                    let (wanted, at) = match self.mine(turn) {
                        Ok(s) => (s.playing, s.position()),
                        Err(_) => continue,
                    };
                    if !again && wanted && self.server.starved() {
                        self.load_again(turn, at, true, true);
                    } else if !self.server.was_asked() {
                        self.trouble(turn, NOT_FETCHED);
                    } else {
                        self.trouble(turn, NOT_PLAYED);
                    }
                }
                Err(Stop::Failed) => self.trouble(turn, NOT_PLAYED),
            }
        }
        {
            let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
            let _ = self.link().stop();
        }
        self.server.close();
    }

    fn empty_queue(&self) {
        let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
        if std::mem::take(&mut self.lock().left_in_queue) {
            let _ = self.link().clear_next();
        }
    }

    fn hush(&self) -> Result<(), LinkError> {
        let link = self.link();
        match link.status()?.doing {
            Doing::Playing => match link.pause() {
                Err(LinkError::Refused(_)) => link.stop(),
                other => other,
            },
            Doing::Loading => link.stop(),
            _ => Ok(()),
        }
    }

    fn show_and_follow(self: &Arc<Self>, turn: u64, load: Load) -> Result<(), Stop> {
        while self.mine(turn)?.preparing.as_ref().is_some_and(|(id, _)| *id == load.video.id) {
            self.nap(turn, Duration::from_millis(50))?;
        }
        let waiting = {
            let mut s = self.mine(turn)?;
            s.stop_preparing();
            s.next.take().filter(|n| n.video.id == load.video.id && n.ready.file.is_open()).map(|n| n.ready)
        };
        // The provider is the slowest of all, so it is asked while the TV is being told to wait.
        let finding = waiting.is_none().then(|| self.look_for(&load.video));
        if load.had_video {
            let _ = self.link().pause();
        }
        // The TV may have changed its addresses since.
        if let Ok(Some((_, link))) = DlnaTv::open(&self.location) {
            *self.link.write().unwrap_or_else(|e| e.into_inner()) = Arc::new(link);
        }
        self.empty_queue();
        let ready = match waiting.filter(|r| self.server.advance(&r.address)) {
            Some(r) => r,
            None => match self.prepare_insisting(turn, &load, finding) {
                Ok(r) => r,
                Err(Stop::Changed) => return Err(Stop::Changed),
                Err(_) => {
                    self.trouble(turn, UNAVAILABLE);
                    return Ok(());
                }
            },
        };
        self.show(turn, &ready, load.from_ms, load.had_video)?;
        let me = self.clone();
        std::thread::spawn(move || {
            let spare = files::has_spare_connection(&load.video.url);
            if let Ok(mut s) = me.mine(turn) {
                s.spare = spare;
            }
        });
        self.follow(turn, ready)
    }

    fn look_for(self: &Arc<Self>, video: &Video) -> Finding {
        let (tell, told) = mpsc::channel();
        let wanted = Arc::new(AtomicBool::new(true));
        let (me, video, still) = (self.clone(), video.clone(), wanted.clone());
        std::thread::spawn(move || {
            if let Err(unwanted) = tell.send(files::open(&video, &me.accepted, &still)) {
                let_go(unwanted.0);
            }
        });
        Finding { told, wanted }
    }

    fn prepare_insisting(self: &Arc<Self>, turn: u64, load: &Load, mut finding: Option<Finding>) -> Result<Prepared, Stop> {
        let since = Instant::now();
        loop {
            let finding = finding.take().unwrap_or_else(|| self.look_for(&load.video));
            let found = loop {
                match finding.told.recv_timeout(Duration::from_millis(30)) {
                    Ok(found) => break found,
                    Err(mpsc::RecvTimeoutError::Timeout) => drop(self.mine(turn)?),
                    Err(mpsc::RecvTimeoutError::Disconnected) => break Err(lan::fail("panic")),
                }
            };
            if let Err(changed) = self.mine(turn).map(drop) {
                let_go(found);
                return Err(changed);
            }
            // Without an answer it is the internet, which comes back; a refusal is final.
            let patience = match found {
                Ok(file) => return self.publish(&load.video, file, false).map_err(|_| Stop::Failed),
                Err(_) if load.patient => GIVE_UP,
                Err(e) if e.kind() == io::ErrorKind::NotConnected => RECOVER,
                Err(_) => Duration::ZERO,
            };
            if !self.mine(turn)?.playing || since.elapsed() >= patience {
                return Err(Stop::Failed);
            }
            self.nap(turn, INSIST)?;
        }
    }

    fn publish(&self, video: &Video, file: Arc<dyn TvFile>, next: bool) -> io::Result<Prepared> {
        // The address on the Wi-Fi may have changed since the connection.
        let known = self.me.filter(|ip| UdpSocket::bind((*ip, 0)).is_ok()).map(IpAddr::V4);
        let me = known.map_or_else(|| lan::address_towards(&self.location), Ok)?;
        Ok(Prepared { address: self.server.publish(file.clone(), me, next), title: video.title.clone(), file })
    }

    fn show(&self, turn: u64, ready: &Prepared, from_ms: i64, had_video: bool) -> Result<(), Stop> {
        {
            let mut s = self.mine(turn)?;
            s.duration_ms = ready.file.duration_ms();
            s.live = ready.file.is_live();
        }
        let from_ms = if ready.file.is_live() { 0 } else { from_ms };
        if !(had_video && self.skip_to(turn, ready)?) {
            // What is sent outright must not stay in the queue as well.
            self.mine(turn)?.forget_queued();
            self.empty_queue();
            if !self.send(turn, ready, false)? {
                self.send(turn, ready, true)?;
            }
        }
        self.server.settle();
        self.begin(turn, from_ms)
    }

    /// Changes through the TV's queue. Given another address outright, many TVs close their player and open
    /// it again; what comes from the queue takes the place of the picture that is there.
    ///
    /// Returns false when the video still has to be sent the ordinary way.
    fn skip_to(&self, turn: u64, ready: &Prepared) -> Result<bool, Stop> {
        let link = self.link();
        if self.ignores_next.load(Ordering::Acquire) || !link.has_queue() {
            return Ok(false);
        }
        let Ok(now) = link.status() else { return Ok(false) };
        let is_ours = !now.address.trim().is_empty() && self.mine(turn)?.over.iter().any(|a| shows(&now, a));
        if !is_ours || !matches!(now.doing, Doing::Playing | Doing::Paused) {
            return Ok(false);
        }
        let ordered = {
            let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
            {
                let mut s = self.mine(turn)?;
                s.left_in_queue = true;
                // If something else is chosen meanwhile, the TV may still arrive here.
                s.queued = ready.address.clone();
            }
            link.load_next(&ready.sheet()).and_then(|()| link.next())
        };
        if ordered.is_err() {
            self.ignores_next.store(matches!(ordered, Err(LinkError::Refused(_))), Ordering::Release);
            return Ok(false);
        }
        let since = Instant::now();
        let mut ignored_for = Duration::ZERO;
        let mut arrived = false;
        let mut resumed = false;
        let mut outage = Outage::default();
        loop {
            self.nap(turn, OPENING)?;
            let status = link.status().ok();
            if outage.left_it_waiting(status.as_ref()) {
                return Ok(false);
            }
            // Without an answer it is the Wi-Fi, and not the TV.
            if status.is_some() && !arrived {
                ignored_for += OPENING;
            }
            let there = status.as_ref().is_some_and(|s| !s.address.trim().is_empty() && shows(s, &ready.address));
            if there && !arrived {
                arrived = true;
                let mut s = self.mine(turn)?;
                s.left_in_queue = false;
                s.queued.clear();
                s.address = ready.address.clone();
            }
            match status.map(|s| s.doing) {
                Some(Doing::Playing) if there => return Ok(true),
                // It was waiting on the picture of the other video.
                Some(Doing::Paused) if there && !resumed => {
                    resumed = true;
                    let _ = link.play();
                }
                Some(Doing::Stopped) if there && since.elapsed() >= REFUSED => return Ok(false),
                _ => {}
            }
            if !arrived && ignored_for >= REFUSED {
                self.ignores_next.store(true, Ordering::Release);
                return Ok(false);
            }
            if since.elapsed() >= OPEN {
                return Ok(false);
            }
        }
    }

    fn send(&self, turn: u64, ready: &Prepared, close: bool) -> Result<bool, Stop> {
        let link = self.link();
        let ordered = {
            let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
            if close {
                let _ = link.stop();
            }
            link.load(&ready.sheet()).and_then(|()| {
                // The TV let go of what it had before.
                self.server.cut_forgotten();
                if self.lock().turn == turn { link.play() } else { Ok(()) }
            })
        };
        drop(self.mine(turn)?);
        match ordered {
            Ok(()) => {}
            Err(LinkError::Refused(_)) if !close => return Ok(false),
            Err(LinkError::Refused(_)) => return Err(Stop::Refused),
            Err(LinkError::Network(_)) => return Err(Stop::Failed),
        }
        {
            let mut s = self.mine(turn)?;
            s.address = ready.address.clone();
            s.over.retain(|a| *a != ready.address);
        }
        let mut waited = Duration::ZERO;
        let mut opening = false;
        let mut stopped_for = Duration::ZERO;
        let mut outage = Outage::default();
        loop {
            let st = link.status().ok();
            if outage.left_it_waiting(st.as_ref()) {
                let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
                if self.lock().turn == turn {
                    let _ = link.load(&ready.sheet()).and_then(|()| link.play());
                }
                waited = Duration::ZERO;
            }
            let old = !close && st.as_ref().is_some_and(|s| !shows(s, &ready.address));
            let doing = st.as_ref().map(|s| s.doing);
            if doing == Some(Doing::Playing) && !old {
                return Ok(true);
            }
            opening |= doing == Some(Doing::Loading);
            if opening && doing == Some(Doing::Paused) && st.as_ref().is_some_and(|s| !s.address.trim().is_empty() && shows(s, &ready.address)) {
                return Ok(true);
            }
            let idle = if close { opening && doing == Some(Doing::Stopped) } else { doing.is_some() && (old || doing != Some(Doing::Loading)) };
            stopped_for = if idle { stopped_for + OPENING } else { Duration::ZERO };
            if !close && !old && !opening && stopped_for == REFUSED / 2 {
                let _ = link.play();
            }
            if stopped_for >= REFUSED || waited >= OPEN {
                return if !close && !opening { Ok(false) } else { Err(Stop::Refused) };
            }
            self.nap(turn, OPENING)?;
            waited += OPENING;
        }
    }

    fn begin(&self, turn: u64, from_ms: i64) -> Result<(), Stop> {
        let link = self.link();
        let wanted = {
            let s = self.mine(turn)?;
            if s.loading && !s.live { s.said_ms } else { from_ms }
        };
        if wanted > MIN_SEEK_MS {
            let _ = link.seek(wanted);
        }
        if !self.mine(turn)?.playing {
            let _ = link.pause();
        }
        let mut s = self.mine(turn)?;
        s.ordered_at = Some(Instant::now());
        s.resume = (wanted > MIN_SEEK_MS).then(|| (wanted, Instant::now(), 0));
        let playing = s.playing;
        s.say(playing, false, wanted);
        Ok(())
    }

    fn follow(self: &Arc<Self>, turn: u64, first: Prepared) -> Result<(), Stop> {
        let link = self.link();
        let mut ready = first;
        let mut started = Instant::now();
        let mut far_from_end = false;
        let mut holds = true;
        self.mine(turn)?.ask_next_at = started + QUEUE_AFTER;
        let mut failures = 0;
        let mut failing_since = started;
        let mut failed_at: Option<Instant> = None;
        let mut doubted = false;
        let mut still = Still::new();
        // When the picture was last seen moving, with all of the video on its way.
        let mut well_at = started;
        let mut restarted: Option<Instant> = None;
        let mut pause = Pause::default();
        loop {
            let rest = {
                let s = self.mine(turn)?;
                if failures >= MAX_FAILURES {
                    LOST_ASK
                } else if holds && s.duration_ms > 0 && s.playing {
                    let to_hold = (s.duration_ms - HOLD_MS - s.position()).max(0) as u64;
                    Duration::from_millis(to_hold).clamp(OPENING, ASK)
                } else {
                    ASK
                }
            };
            self.nap(turn, rest)?;
            let asked = Instant::now();
            let status = match link.status() {
                Ok(s) => s,
                Err(_) => {
                    if failures == 0 {
                        failing_since = asked;
                    }
                    failures += 1;
                    failed_at = Some(Instant::now());
                    let mut s = self.mine(turn)?;
                    if failures == MAX_FAILURES {
                        let (playing, at) = (s.playing, s.position());
                        s.say(playing, true, at);
                    }
                    if failing_since.elapsed() >= GIVE_UP {
                        return Err(Stop::Failed);
                    }
                    continue;
                }
            };
            failures = 0;
            let mut s = self.mine(turn)?;
            if s.ordered_at.is_some_and(|t| asked.saturating_duration_since(t) < SETTLE) {
                continue;
            }
            if !s.live && s.duration_ms == 0 && status.duration_ms > 0 {
                s.duration_ms = status.duration_ms;
            }
            if !s.queued.is_empty() && !status.address.trim().is_empty() && shows(&status, &s.queued) && !shows(&status, &s.address) {
                let at = s.position();
                let finished = s.duration_ms > 0 && at >= s.duration_ms - END_MS;
                // Going well again, only the person could have changed it.
                let failed = failed_at.is_some_and(|t| t > well_at && t.elapsed() < RECOVER)
                    || ready.file.starved() && ready.file.failed_after(well_at)
                    || ready.file.went_off();
                if s.playing && !finished && failed {
                    s.left_in_queue = false;
                    drop(s);
                    self.load_again(turn, at, false, true);
                    return Ok(());
                }
                if !s.video.goes_on && !s.live && over(&s, &ready, started) {
                    s.next = None;
                    s.left_in_queue = false;
                    s.forget_queued();
                    drop(s);
                    let _ = self.hush();
                    return end(self.mine(turn)?);
                }
                drop(s);
                match self.moved(turn, &status, &ready, started)? {
                    Some(r) => ready = r,
                    None => return Ok(()),
                }
                started = Instant::now();
                far_from_end = false;
                still = Still::new();
                well_at = started;
                self.mine(turn)?.ask_next_at = started + QUEUE_AFTER;
                continue;
            }
            let (at, playing) = (s.position(), s.playing);
            let network = failed_at.is_some_and(|t| t.elapsed() < RECOVER) || ready.file.starved();
            let strayed = !status.address.trim().is_empty() && !shows(&status, &s.address) && s.over.iter().any(|a| shows(&status, a));
            if playing && strayed && s.strays < MAX_STRAYS && (status.doing != Doing::Stopped || network) {
                s.strays += 1;
                drop(s);
                self.load_again(turn, at, false, true);
                return Ok(());
            }
            if started.elapsed() > RECOVER {
                s.strays = 0;
            }
            if let Some((to, begun, tries)) = s.resume {
                let since = begun.elapsed();
                let at_the_start = status.position_ms <= since.as_millis() as i64 + START_MS && to - status.position_ms > START_MS;
                let is_playing = status.doing == Doing::Playing;
                if since > RESUME || !shows(&status, &s.address) || is_playing && !at_the_start {
                    s.resume = None;
                } else if is_playing {
                    if tries < MAX_RESUMES && s.ordered_at.is_none_or(|t| t.elapsed() >= RESUME_AGAIN) {
                        s.resume = Some((to, begun, tries + 1));
                        s.say(playing, false, to);
                        drop(s);
                        {
                            let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
                            let _ = link.seek(to);
                        }
                        self.mine(turn)?.ordered_at = Some(Instant::now());
                    }
                    continue;
                }
            }
            pause.see(&status, at, self.server.asked());
            doubted = !doubted && status.doing != Doing::Stopped && status.position_ms < START_MS && at > 2 * START_MS;
            if doubted {
                continue;
            }
            match meaning(playing, at, s.duration_ms, &status, &s.address, ready.file.delivered()) {
                Meaning::Left => {
                    if playing && network && interrupted(at, s.duration_ms, &status, &s.address) {
                        drop(s);
                        self.load_again(turn, at, false, true);
                        return Ok(());
                    }
                    let is_ours = shows(&status, &s.address);
                    if is_ours && pause.ended_badly(playing, self.server.asked()) {
                        let at = pause.place;
                        drop(s);
                        self.load_again(turn, at, false, true);
                        return Ok(());
                    }
                    s.rest(at);
                    drop(s);
                    return if is_ours && !playing { self.wait_for_the_remote(turn, &ready, at) } else { Ok(()) };
                }
                Meaning::Ended => return end(s),
                Meaning::Follow => {}
            }
            if status.doing == Doing::Playing && status.position_ms < START_MS && at - status.position_ms > RESTART_MS && !s.live {
                if restarted.take().is_some_and(|t| t.elapsed() < TWICE) {
                    let id = s.video.id.clone();
                    s.events.push_back(Event::WantsPrevious { id });
                } else {
                    restarted = Some(Instant::now());
                }
            }
            let near_end = s.duration_ms > 0 && status.position_ms >= s.duration_ms - END_MS;
            let limit = match s.live {
                _ if network && !ready.file.is_asked() => FORGOTTEN,
                true => LIVE_STUCK,
                false => STUCK,
            };
            if still.is_stuck(&status, ready.file.dry() || near_end, limit) {
                drop(s);
                self.load_again(turn, status.position_ms, false, true);
                return Ok(());
            }
            if ready.file.is_fed() && status.doing == Doing::Playing && still.since.elapsed() < OPENING {
                well_at = asked;
            }
            let loading = status.doing == Doing::Loading;
            let shown = if loading && status.position_ms == 0 { s.said_ms } else { status.position_ms };
            s.say(status.doing != Doing::Paused, loading, shown);
            if status.doing != Doing::Playing {
                continue;
            }
            if s.duration_ms <= 0 {
                self.look_ahead(s, &ready, i64::MAX);
                continue;
            }
            let left = left_ms(s.duration_ms, &status);
            if left > HOLD_MS {
                far_from_end = true;
            } else if far_from_end && holds {
                drop(s);
                match link.pause() {
                    Ok(()) => return end(self.mine(turn)?),
                    Err(LinkError::Refused(_)) => holds = false,
                    Err(LinkError::Network(_)) => {}
                }
                s = self.mine(turn)?;
            }
            if !s.video.goes_on && left <= UNQUEUE_MS {
                s.stop_preparing();
                if let Some(next) = s.next.take() {
                    next.ready.file.halt();
                }
                s.forget_queued();
                drop(s);
                self.empty_queue();
                continue;
            }
            self.look_ahead(s, &ready, left);
        }
    }

    /// The TV gave up a paused video. Play on its remote still works while nothing else is on: the TV tries
    /// to open the video again, and here it is given back at the right place.
    fn wait_for_the_remote(&self, turn: u64, ready: &Prepared, at: i64) -> Result<(), Stop> {
        let mut asked = None;
        let mut heard = Instant::now();
        loop {
            self.nap(turn, LOST_ASK)?;
            let Ok(status) = self.link().status() else {
                if heard.elapsed() >= GIVE_UP {
                    return Ok(());
                }
                continue;
            };
            heard = Instant::now();
            if !shows(&status, &ready.address) {
                return Ok(());
            }
            let now = self.server.asked();
            // Without an address it could be anything else playing.
            let is_on = matches!(status.doing, Doing::Playing | Doing::Loading) && !status.address.trim().is_empty();
            // What it asked for right after stopping still belongs to the stop.
            if is_on || now > *asked.get_or_insert(now) {
                self.load_again(turn, at, false, true);
                return Ok(());
            }
        }
    }

    fn moved(&self, turn: u64, status: &TvStatus, old: &Prepared, started: Instant) -> Result<Option<Prepared>, Stop> {
        let (next, at) = {
            let mut s = self.mine(turn)?;
            let ended = over(&s, old, started);
            let Some(next) = s.next.take() else {
                let at = s.position();
                s.rest(at);
                return Ok(None);
            };
            let at = next.video.resume_ms;
            let from = std::mem::replace(&mut s.video, next.video.clone()).id;
            s.events.push_back(Event::Moved { from, to: next.video.id.clone(), ended });
            // Only now may the provider be asked, and the previous video lets go of it first.
            old.file.halt();
            next.ready.file.allow();
            let good = status.doing != Doing::Stopped && self.server.advance(&next.ready.address);
            if !good {
                let video = next.video;
                s.choose(video, at, true, false, false);
                return Ok(None);
            }
            s.stop_preparing();
            s.warm = false;
            s.queued.clear();
            s.left_in_queue = false;
            s.upcoming = None;
            s.asked_app_at = None;
            s.forget_address();
            s.address = next.ready.address.clone();
            s.duration_ms = next.ready.file.duration_ms();
            s.seeks += 1;
            s.say(true, true, at);
            (next, at)
        };
        let link = self.link();
        let mut waited = Duration::ZERO;
        let mut outage = Outage::default();
        loop {
            let status = link.status().ok();
            let doing = status.as_ref().map(|s| s.doing);
            if doing == Some(Doing::Playing) {
                break;
            }
            if outage.left_it_waiting(status.as_ref()) {
                self.load_again(turn, at, false, true);
                return Ok(None);
            }
            if doing == Some(Doing::Stopped) || next.ready.file.is_missing() || waited >= OPEN {
                self.load_again(turn, at, false, false);
                return Ok(None);
            }
            self.nap(turn, OPENING)?;
            waited += OPENING;
        }
        self.server.settle();
        {
            let mut s = self.mine(turn)?;
            s.live = next.ready.file.is_live();
            s.duration_ms = next.ready.file.duration_ms();
        }
        self.begin(turn, at)?;
        Ok(Some(next.ready))
    }

    fn look_ahead(self: &Arc<Self>, mut s: MutexGuard<'_, State>, current: &Prepared, left_ms: i64) {
        if s.preparing.is_some() {
            return;
        }
        let near = left_ms <= AHEAD_MS;
        if let Some(have) = &s.next {
            let file = have.ready.file.clone();
            // With a single connection, the next one waits until this video has come whole.
            if near && s.video.goes_on && !s.warm && (s.spare || current.file.finished()) {
                s.warm = true;
                file.warm();
            } else if !near && s.warm {
                s.warm = false;
                file.cool();
            }
            return;
        }
        let now = Instant::now();
        if now < s.ask_next_at {
            return;
        }
        let playing = s.video.id.clone();
        let video = match &s.upcoming {
            Some((after, video)) if *after == playing => video.clone(),
            _ => {
                if s.asked_app_at.is_none_or(|t| t.elapsed() >= NEXT_AGAIN) {
                    s.asked_app_at = Some(now);
                    s.events.push_back(Event::WantsNext { id: playing });
                }
                return;
            }
        };
        s.ask_next_at = now + NEXT_AGAIN;
        let Some(video) = video else {
            s.upcoming = None;
            return;
        };
        let wanted = Arc::new(AtomicBool::new(true));
        s.preparing = Some((video.id.clone(), wanted.clone()));
        drop(s);
        let me = self.clone();
        std::thread::spawn(move || me.prepare_next(video, playing, &wanted));
    }

    fn prepare_next(&self, video: Video, playing: String, wanted: &Arc<AtomicBool>) {
        let finish = |s: &mut State| {
            if s.preparing.as_ref().is_some_and(|(_, w)| Arc::ptr_eq(w, wanted)) {
                s.preparing = None;
            }
        };
        let file = Arc::new(files::LaterFile::new(&video, &self.accepted));
        let ready = self.publish(&video, file, true).ok();
        let mut s = self.lock();
        let Some(ready) = ready.filter(|_| wanted.load(Ordering::Acquire)) else { return finish(&mut s) };
        s.warm = false;
        s.next = Some(Next { video, ready: ready.clone() });
        if s.video.id != playing {
            return finish(&mut s);
        }
        let turn = s.turn;
        drop(s);
        let queued = {
            let _one = self.sending.lock().unwrap_or_else(|e| e.into_inner());
            let link = self.link();
            let has = link.has_queue();
            let still = {
                let mut s = self.lock();
                s.left_in_queue |= s.turn == turn && has;
                s.turn == turn
            };
            still && link.load_next(&ready.sheet()).is_ok()
        };
        let mut s = self.lock();
        if queued && s.turn == turn && s.video.id == playing {
            s.forget_queued();
            s.queued = ready.address;
        }
        finish(&mut s);
    }
}

/// Whether the TV went on opening a video whose request was lost in an outage.
#[derive(Default)]
struct Outage {
    happened: bool,
    back: Option<Instant>,
}

impl Outage {
    fn left_it_waiting(&mut self, status: Option<&TvStatus>) -> bool {
        match status.map(|s| s.doing) {
            None => (self.happened, self.back) = (true, None),
            Some(Doing::Loading) if self.happened => {
                if self.back.get_or_insert_with(Instant::now).elapsed() >= BACK {
                    *self = Outage::default();
                    return true;
                }
            }
            Some(_) => {}
        }
        false
    }
}

/// Follows a pause until the picture moves again.
#[derive(Default)]
struct Pause {
    since: Option<Instant>,
    /// It was long, and is over.
    waking: bool,
    place: i64,
    /// How many times the TV had asked for videos until then.
    asked: usize,
}

impl Pause {
    fn see(&mut self, status: &TvStatus, at: i64, asked: usize) {
        match status.doing {
            Doing::Paused => {
                self.since.get_or_insert_with(Instant::now);
                (self.waking, self.place, self.asked) = (false, at, asked);
            }
            Doing::Playing | Doing::Loading => {
                self.waking |= self.is_long();
                self.since = None;
                self.waking &= status.position_ms < self.place + START_MS;
            }
            Doing::Stopped => {}
        }
    }

    fn is_long(&self) -> bool {
        self.since.is_some_and(|t| t.elapsed() >= LONG_PAUSE)
    }

    /// Whether the TV stopped because it could not go on, and not because the person wanted it to.
    fn ended_badly(&self, playing: bool, asked: usize) -> bool {
        self.waking || self.is_long() && (playing || asked > self.asked)
    }
}

/// Whether the picture stands still although the video is arriving.
struct Still {
    at_ms: i64,
    since: Instant,
    /// Some TVs always tell the same place, and nothing can be learnt from those.
    moves: u32,
}

impl Still {
    fn new() -> Self {
        Still { at_ms: 0, since: Instant::now(), moves: 0 }
    }

    fn is_stuck(&mut self, status: &TvStatus, expected: bool, limit: Duration) -> bool {
        let moved = status.position_ms != self.at_ms;
        self.at_ms = status.position_ms;
        self.moves += u32::from(moved);
        if moved || expected || self.moves < 3 || matches!(status.doing, Doing::Paused | Doing::Stopped) {
            self.since = Instant::now();
        }
        self.since.elapsed() >= limit
    }
}

/// Whether the video had reached its end when the TV left it.
fn over(s: &State, file: &Prepared, started: Instant) -> bool {
    if s.duration_ms > 0 {
        s.position() >= s.duration_ms - END_MS
    } else {
        file.file.delivered() && started.elapsed() > CALM
    }
}

fn end(mut s: MutexGuard<'_, State>) -> Result<(), Stop> {
    let id = s.video.id.clone();
    s.rest(0);
    s.events.push_back(Event::Ended { id });
    Ok(())
}

#[derive(Debug, PartialEq)]
enum Meaning {
    Follow,
    Ended,
    Left,
}

fn meaning(playing: bool, position_ms: i64, duration_ms: i64, status: &TvStatus, address: &str, delivered: bool) -> Meaning {
    if !address.is_empty() && !shows(status, address) {
        return Meaning::Left;
    }
    if status.doing != Doing::Stopped {
        return Meaning::Follow;
    }
    let over = if duration_ms > 0 { position_ms >= duration_ms - END_MS } else { delivered };
    if playing && over { Meaning::Ended } else { Meaning::Left }
}

fn interrupted(position_ms: i64, duration_ms: i64, status: &TvStatus, address: &str) -> bool {
    status.doing == Doing::Stopped && (duration_ms == 0 || position_ms < duration_ms - END_MS) && (address.is_empty() || shows(status, address))
}

fn left_ms(duration_ms: i64, status: &TvStatus) -> i64 {
    let whole = if (0..=END_MS).contains(&(duration_ms - status.duration_ms)) { status.duration_ms } else { duration_ms };
    whole - status.position_ms
}

fn shows(status: &TvStatus, address: &str) -> bool {
    let secret = |a: &str| a.rsplit('/').next().unwrap_or("").to_string();
    status.address.trim().is_empty() || secret(&status.address) == secret(address)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn status(doing: Doing, address: &str) -> TvStatus {
        TvStatus { doing, position_ms: 0, duration_ms: 0, address: address.into() }
    }

    #[test]
    fn only_the_end_goes_on_to_the_next() {
        let stopped = status(Doing::Stopped, "http://tv/a.mp4");
        assert_eq!(meaning(true, 595_000, 600_000, &stopped, "http://phone/a.mp4", false), Meaning::Ended);
        assert_eq!(meaning(true, 300_000, 600_000, &stopped, "http://phone/a.mp4", false), Meaning::Left);
        assert_eq!(meaning(false, 595_000, 600_000, &stopped, "http://phone/a.mp4", false), Meaning::Left);
        assert_eq!(meaning(true, 0, 0, &stopped, "http://phone/a.mp4", true), Meaning::Ended);
        assert_eq!(meaning(true, 1, 600_000, &status(Doing::Playing, "http://other/b.mp4"), "http://phone/a.mp4", false), Meaning::Left);
        assert_eq!(meaning(true, 1, 600_000, &status(Doing::Paused, ""), "http://phone/a.mp4", false), Meaning::Follow);
    }
}
