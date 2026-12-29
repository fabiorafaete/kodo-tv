//! Writes the index of an MP4 made of fragments again, as a plain file has it: TVs do not know the other.

use std::io;
use std::rc::Rc;

use super::lan::fail;

const MOVIE_SCALE: i64 = 1000;
const MDAT: u64 = 16;

pub fn u32_at(b: &[u8], at: usize) -> io::Result<u32> {
    b.get(at..at + 4).map(|v| u32::from_be_bytes([v[0], v[1], v[2], v[3]])).ok_or_else(|| fail("strange index"))
}

pub fn i64_at(b: &[u8], at: usize) -> io::Result<i64> {
    Ok(((u32_at(b, at)? as i64) << 32) | u32_at(b, at + 4)? as i64)
}

fn i32_at(b: &[u8], at: usize) -> io::Result<i32> {
    u32_at(b, at).map(|v| v as i32)
}

fn byte_at(b: &[u8], at: usize) -> io::Result<u8> {
    b.get(at).copied().ok_or_else(|| fail("strange index"))
}

#[derive(Clone, Copy)]
struct Part {
    kind: [u8; 4],
    start: usize,
    from: usize,
    to: usize,
}

fn boxes(b: &[u8], from: usize, to: usize) -> io::Result<Vec<Part>> {
    let mut all = Vec::new();
    let mut at = from;
    while at + 8 <= to {
        let size = match u32_at(b, at)? as usize {
            0 => to - at,
            s => s,
        };
        if size < 8 || size > to - at {
            return Err(fail("strange index"));
        }
        all.push(Part { kind: [b[at + 4], b[at + 5], b[at + 6], b[at + 7]], start: at, from: at + 8, to: at + size });
        at += size;
    }
    Ok(all)
}

impl Part {
    fn child(self, b: &[u8], path: &[&[u8; 4]]) -> io::Result<Option<Part>> {
        let mut at = self;
        for kind in path {
            let Some(next) = boxes(b, at.from, at.to)?.into_iter().find(|c| c.kind == **kind) else { return Ok(None) };
            at = next;
        }
        Ok(Some(at))
    }

    fn must(self, b: &[u8], path: &[&[u8; 4]]) -> io::Result<Part> {
        self.child(b, path)?.ok_or_else(|| fail("strange index"))
    }
}

pub struct Track {
    id: i32,
    timescale: i64,
    init: Rc<Vec<u8>>,
    trak: Part,
    media_time: i64,
    usual: [i32; 3],
    sizes: Vec<i32>,
    deltas: Vec<i32>,
    shifts: Vec<i32>,
    syncs: Vec<i32>,
    chunks: Vec<u64>,
    chunk_sizes: Vec<i32>,
    first_time: Option<i64>,
    time: i64,
}

impl Track {
    fn length(&self) -> i64 {
        self.time - self.first_time.unwrap_or(0)
    }
    fn length_ms(&self) -> i64 {
        self.length() * MOVIE_SCALE / self.timescale
    }
    fn first_ms(&self) -> i64 {
        self.first_time.unwrap_or(0) * MOVIE_SCALE / self.timescale
    }
}

pub fn tracks(init: Vec<u8>) -> io::Result<Vec<Track>> {
    let init = Rc::new(init);
    let b: &[u8] = &init;
    let moov = boxes(b, 0, b.len())?.into_iter().find(|p| &p.kind == b"moov").ok_or_else(|| fail("no index"))?;
    let mut usual = Vec::new();
    if let Some(mvex) = moov.child(b, &[b"mvex"])? {
        for t in boxes(b, mvex.from, mvex.to)?.into_iter().filter(|p| &p.kind == b"trex") {
            usual.push((i32_at(b, t.from + 4)?, [i32_at(b, t.from + 12)?, i32_at(b, t.from + 16)?, i32_at(b, t.from + 20)?]));
        }
    }
    let mut all = Vec::new();
    for trak in boxes(b, moov.from, moov.to)?.into_iter().filter(|p| &p.kind == b"trak") {
        let Some(hdlr) = trak.child(b, &[b"mdia", b"hdlr"])? else { continue };
        if !matches!(b.get(hdlr.from + 8..hdlr.from + 12), Some(b"vide" | b"soun")) {
            continue;
        }
        let long = |p: Part| Ok::<_, io::Error>(byte_at(b, p.from)? == 1);
        let tkhd = trak.must(b, &[b"tkhd"])?;
        let id = i32_at(b, tkhd.from + if long(tkhd)? { 20 } else { 12 })?;
        let mdhd = trak.must(b, &[b"mdia", b"mdhd"])?;
        let timescale = u32_at(b, mdhd.from + if long(mdhd)? { 20 } else { 12 })? as i64;
        if timescale == 0 {
            return Err(fail("strange index"));
        }
        let mut media_time = 0;
        if let Some(e) = trak.child(b, &[b"edts", b"elst"])? {
            let long = long(e)?;
            for i in 0..u32_at(b, e.from + 4)? as usize {
                let t = if long { i64_at(b, e.from + 8 + i * 20 + 8)? } else { i32_at(b, e.from + 8 + i * 12 + 4)? as i64 };
                if t >= 0 {
                    media_time = t;
                    break;
                }
            }
        }
        all.push(Track {
            id,
            timescale,
            init: init.clone(),
            trak,
            media_time,
            usual: usual.iter().find(|(i, _)| *i == id).map_or([0; 3], |(_, u)| *u),
            sizes: Vec::new(),
            deltas: Vec::new(),
            shifts: Vec::new(),
            syncs: Vec::new(),
            chunks: Vec::new(),
            chunk_sizes: Vec::new(),
            first_time: None,
            time: 0,
        });
    }
    if all.is_empty() { Err(fail("no video")) } else { Ok(all) }
}

pub fn add(tracks: &mut [Track], moof: &[u8], at: u64) -> io::Result<()> {
    let mut follow = at;
    for traf in boxes(moof, 8, moof.len())?.into_iter().filter(|p| &p.kind == b"traf") {
        let inside = boxes(moof, traf.from, traf.to)?;
        let tfhd = inside.iter().find(|p| &p.kind == b"tfhd").ok_or_else(|| fail("strange part"))?;
        let has = u32_at(moof, tfhd.from)? & 0xffffff;
        let id = i32_at(moof, tfhd.from + 4)?;
        let Some(track) = tracks.iter_mut().find(|t| t.id == id) else { continue };
        if has & 1 != 0 {
            return Err(fail("places of another file"));
        }
        let mut p = tfhd.from + 8;
        let mut given = |bit: u32, otherwise: i32| -> io::Result<i32> {
            if has & bit == 0 {
                return Ok(otherwise);
            }
            p += 4;
            i32_at(moof, p - 4)
        };
        given(2, 0)?;
        let duration = given(8, track.usual[0])?;
        let size = given(16, track.usual[1])?;
        let flags = given(32, track.usual[2])?;
        if let Some(t) = inside.iter().find(|p| &p.kind == b"tfdt") {
            let time = if byte_at(moof, t.from)? == 1 { i64_at(moof, t.from + 4)? } else { u32_at(moof, t.from + 4)? as i64 };
            if track.first_time.is_none() {
                track.first_time = Some(time);
                track.time = time;
            } else if let Some(last) = track.deltas.last_mut() {
                let fixed = *last as i64 + (time - track.time);
                if (1..=track.timescale * 10).contains(&fixed) {
                    *last = fixed as i32;
                    track.time = time;
                }
            }
        }
        track.first_time.get_or_insert(0);
        for trun in inside.iter().filter(|p| &p.kind == b"trun") {
            let with = u32_at(moof, trun.from)? & 0xffffff;
            let count = i32_at(moof, trun.from + 4)?;
            let mut q = trun.from + 8;
            let mut next = |bit: u32, otherwise: i32| -> io::Result<i32> {
                if with & bit == 0 {
                    return Ok(otherwise);
                }
                q += 4;
                i32_at(moof, q - 4)
            };
            if with & 1 != 0 {
                follow = at.checked_add_signed(next(1, 0)? as i64).ok_or_else(|| fail("strange part"))?;
            }
            let first = next(4, -1)?;
            if count <= 0 {
                continue;
            }
            track.chunks.push(follow);
            track.chunk_sizes.push(count);
            for i in 0..count {
                let d = next(0x100, duration)?;
                let s = next(0x200, size)?;
                let f = next(0x400, if i == 0 && with & 4 != 0 { first } else { flags })?;
                track.shifts.push(next(0x800, 0)?);
                track.deltas.push(d);
                track.sizes.push(s);
                if f & 0x10000 == 0 {
                    track.syncs.push(track.sizes.len() as i32);
                }
                track.time += d as i64;
                follow += s.max(0) as u64;
            }
        }
    }
    Ok(())
}

#[derive(Default)]
struct Out(Vec<u8>);

impl Out {
    fn int(&mut self, v: i64) -> &mut Self {
        self.0.extend((v as i32).to_be_bytes());
        self
    }
    fn ints(&mut self, all: impl IntoIterator<Item = i64>) -> &mut Self {
        for v in all {
            self.int(v);
        }
        self
    }
    fn long(&mut self, v: i64) -> &mut Self {
        self.0.extend(v.to_be_bytes());
        self
    }
    fn raw(&mut self, b: &[u8]) -> &mut Self {
        self.0.extend(b);
        self
    }
    fn part(&mut self, kind: &[u8; 4], what: impl FnOnce(&mut Out) -> io::Result<()>) -> io::Result<&mut Self> {
        let mut inside = Out::default();
        what(&mut inside)?;
        self.int(inside.0.len() as i64 + 8).raw(kind).raw(&inside.0);
        Ok(self)
    }
}

pub fn head(tracks: Vec<Track>, media_size: u64) -> io::Result<Vec<u8>> {
    let used: Vec<Track> = tracks.into_iter().filter(|t| !t.sizes.is_empty()).collect();
    let begin = used.iter().map(Track::first_ms).min().ok_or_else(|| fail("no video"))?;
    let mut out = Out::default();
    out.part(b"ftyp", |o| {
        o.raw(b"isom").int(512).raw(b"isomiso2avc1mp41");
        Ok(())
    })?;
    let size = out.0.len() + index(&used, begin, 0)?.len() + MDAT as usize;
    let moov = index(&used, begin, size as u64)?;
    out.raw(&moov).int(1).raw(b"mdat").long((media_size + MDAT) as i64);
    Ok(out.0)
}

fn index(tracks: &[Track], begin_ms: i64, moved: u64) -> io::Result<Vec<u8>> {
    let late = |t: &Track| t.first_ms() - begin_ms;
    let mut out = Out::default();
    out.part(b"moov", |o| {
        o.part(b"mvhd", |o| {
            let length = tracks.iter().map(|t| t.length_ms() + late(t)).max().unwrap_or(0);
            o.ints([0, 0, 0, MOVIE_SCALE, length, 0x10000]).raw(&[1, 0]).raw(&[0; 10]);
            o.ints([0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000]).raw(&[0; 24]).int(tracks.len() as i64 + 1);
            Ok(())
        })?;
        for (i, t) in tracks.iter().enumerate() {
            o.part(b"trak", |o| trak(o, t, i, late(t), moved, tracks))?;
        }
        Ok(())
    })?;
    Ok(out.0)
}

fn trak(o: &mut Out, t: &Track, i: usize, late: i64, moved: u64, all: &[Track]) -> io::Result<()> {
    let b: &[u8] = &t.init;
    let whole = |o: &mut Out, p: Part| {
        o.raw(&b[p.start..p.to]);
    };
    let back = -(t.shifts.iter().copied().min().unwrap_or(0).min(0) as i64);
    o.part(b"tkhd", |o| {
        let old = t.trak.must(b, &[b"tkhd"])?;
        o.ints([7, 0, 0, i as i64 + 1, 0, t.length_ms() + late]);
        o.raw(&b[old.to.checked_sub(60).filter(|f| *f >= old.from).ok_or_else(|| fail("strange index"))?..old.to]);
        Ok(())
    })?;
    if late > 0 || t.media_time + back > 0 {
        o.part(b"edts", |o| {
            o.part(b"elst", |o| {
                o.ints([0, if late > 0 { 2 } else { 1 }]);
                if late > 0 {
                    o.ints([late, -1, 0x10000]);
                }
                o.ints([(t.length_ms() - t.media_time * MOVIE_SCALE / t.timescale).max(1), t.media_time + back, 0x10000]);
                Ok(())
            })?;
            Ok(())
        })?;
    }
    o.part(b"mdia", |o| {
        o.part(b"mdhd", |o| {
            let old = t.trak.must(b, &[b"mdia", b"mdhd"])?;
            let long = t.length() > i32::MAX as i64;
            o.int(if long { 1 << 24 } else { 0 }).raw(if long { &[0; 16] } else { &[0; 8] }).int(t.timescale);
            if long { o.long(t.length()) } else { o.int(t.length()) };
            o.raw(&b[old.to - 4..old.to]);
            Ok(())
        })?;
        whole(o, t.trak.must(b, &[b"mdia", b"hdlr"])?);
        o.part(b"minf", |o| {
            let minf = t.trak.must(b, &[b"mdia", b"minf"])?;
            for c in boxes(b, minf.from, minf.to)?.into_iter().filter(|c| &c.kind != b"stbl") {
                whole(o, c);
            }
            o.part(b"stbl", |o| {
                whole(o, minf.must(b, &[b"stbl", b"stsd"])?);
                runs(o, b"stts", &t.deltas, 0)?;
                if t.shifts.iter().any(|s| *s != 0) {
                    runs(o, b"ctts", &t.shifts, back)?;
                }
                if !t.syncs.is_empty() && t.syncs.len() < t.sizes.len() {
                    list(o, b"stss", &[], &t.syncs)?;
                }
                o.part(b"stsc", |o| {
                    let change: Vec<usize> = (0..t.chunk_sizes.len()).filter(|&n| n == 0 || t.chunk_sizes[n] != t.chunk_sizes[n - 1]).collect();
                    o.ints([0, change.len() as i64]);
                    for n in change {
                        o.ints([n as i64 + 1, t.chunk_sizes[n] as i64, 1]);
                    }
                    Ok(())
                })?;
                list(o, b"stsz", &[0], &t.sizes)?;
                let long = all.iter().filter_map(|t| t.chunks.last()).max().is_some_and(|c| *c > 0xffff_ffff - (16 << 20));
                o.part(if long { b"co64" } else { b"stco" }, |o| {
                    o.ints([0, t.chunks.len() as i64]);
                    for c in &t.chunks {
                        let at = (c + moved) as i64;
                        if long { o.long(at) } else { o.int(at) };
                    }
                    Ok(())
                })?;
                Ok(())
            })?;
            Ok(())
        })?;
        Ok(())
    })?;
    Ok(())
}

fn list(o: &mut Out, kind: &[u8; 4], before: &[i64], values: &[i32]) -> io::Result<()> {
    o.part(kind, |o| {
        o.int(0).ints(before.iter().copied()).int(values.len() as i64).ints(values.iter().map(|v| *v as i64));
        Ok(())
    })?;
    Ok(())
}

fn runs(o: &mut Out, kind: &[u8; 4], values: &[i32], plus: i64) -> io::Result<()> {
    let found: Vec<&[i32]> = values.chunk_by(|a, b| a == b).collect();
    o.part(kind, |o| {
        o.ints([0, found.len() as i64]);
        for run in found {
            o.ints([run.len() as i64, run[0] as i64 + plus]);
        }
        Ok(())
    })?;
    Ok(())
}
