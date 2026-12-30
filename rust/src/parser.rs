use std::collections::{HashMap, HashSet};
use reqwest::Client;
use url::Url;

use crate::http_client::fetch_text_with_retry;
use crate::models::{Category, Channel, ContentKind, ParsedCatalog, SeriesItem, StreamVariant, VodItem};

/// Parses an M3U / M3U8 IPTV playlist into categories and numbered channels.
pub fn parse_m3u(content: &str) -> ParsedCatalog {
    let mut catalog = ParsedCatalog::default();
    let mut seen_categories: HashSet<String> = HashSet::new();
    let mut next_number: u32 = 1;

    let mut pending_name: Option<String> = None;
    let mut pending_logo: Option<String> = None;
    let mut pending_group: Option<String> = None;
    let mut pending_chno: Option<u32> = None;

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with("#EXTINF:") {
            pending_logo = extract_attr(line, "tvg-logo");
            pending_group = extract_attr(line, "group-title");
            pending_chno = extract_attr(line, "tvg-chno").and_then(|v| v.parse::<u32>().ok());
            pending_name = line.rsplit_once(',').map(|(_, name)| name.trim().to_string());
        } else if !line.starts_with('#') {
            let name = pending_name.take().filter(|s| !s.is_empty()).unwrap_or_else(|| format!("Canal {next_number}"));
            let category_name = pending_group
                .take()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "Geral".to_string());
            let category_id = slugify(&category_name);

            if seen_categories.insert(category_id.clone()) {
                catalog.categories.push(Category {
                    id: category_id.clone(),
                    name: category_name.clone(),
                    kind: ContentKind::Live,
                });
            }

            let number = pending_chno.take().unwrap_or(next_number);
            next_number = next_number.max(number) + 1;

            catalog.channels.push(Channel {
                id: format!("ch_{number}_{}", slugify(&name)),
                number,
                name,
                category_id,
                category_name,
                logo_url: pending_logo.take().filter(|s| !s.is_empty()),
                stream_url: line.to_string(),
                epg_now: None,
                epg_id: None,
            });
        }
    }

    catalog
}

/// Parses Xtream Codes `get_live_streams` JSON into numbered `Channel` items.
pub fn parse_xtream_live(
    json: &str,
    base_url: &str,
    username: &str,
    password: &str,
    categories: &[Category],
) -> Result<Vec<Channel>, String> {
    let raw: Vec<serde_json::Value> =
        serde_json::from_str(json).map_err(|e| format!("invalid xtream live json: {e}"))?;
    let cat_map = build_category_map(categories);
    let base = base_url.trim_end_matches('/');
    let mut channels = Vec::with_capacity(raw.len());

    for (idx, item) in raw.iter().enumerate() {
        let common = extract_xtream_common(item, idx, &cat_map, "Canal", "Geral");
        let number = item["num"]
            .as_u64()
            .and_then(|n| u32::try_from(n).ok())
            .filter(|&n| n > 0)
            .unwrap_or((idx + 1) as u32);

        channels.push(Channel {
            id: format!("xt_live_{}", common.stream_id),
            number,
            name: common.name,
            category_id: common.category_id,
            category_name: common.category_name,
            logo_url: common.image_url,
            stream_url: format!("{base}/live/{username}/{password}/{}.m3u8", common.stream_id),
            epg_now: None,
            epg_id: value_as_string(&item["epg_channel_id"]),
        });
    }

    Ok(channels)
}

/// Parses Xtream Codes `get_vod_streams` JSON into `VodItem` entries.
pub fn parse_xtream_vod(
    json: &str,
    base_url: &str,
    username: &str,
    password: &str,
    categories: &[Category],
) -> Result<Vec<VodItem>, String> {
    let raw: Vec<serde_json::Value> =
        serde_json::from_str(json).map_err(|e| format!("invalid xtream vod json: {e}"))?;
    let cat_map = build_category_map(categories);
    let base = base_url.trim_end_matches('/');
    let mut movies = Vec::with_capacity(raw.len());

    for (idx, item) in raw.iter().enumerate() {
        let common = extract_xtream_common(item, idx, &cat_map, "Filme", "Filmes");
        let ext = item["container_extension"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("mp4")
            .to_string();

        movies.push(VodItem {
            id: format!("xt_vod_{}", common.stream_id),
            name: common.name,
            category_id: common.category_id,
            category_name: common.category_name,
            cover_url: common.image_url,
            stream_url: format!("{base}/movie/{username}/{password}/{}.{ext}", common.stream_id),
            container_ext: ext,
            duration_ms: 0,
        });
    }

    Ok(movies)
}

/// Parses Xtream Codes `get_series` JSON into `SeriesItem` entries.
pub fn parse_xtream_series(
    json: &str,
    categories: &[Category],
) -> Result<Vec<SeriesItem>, String> {
    let raw: Vec<serde_json::Value> =
        serde_json::from_str(json).map_err(|e| format!("invalid xtream series json: {e}"))?;
    let cat_map = build_category_map(categories);
    let mut series = Vec::with_capacity(raw.len());

    for (idx, item) in raw.iter().enumerate() {
        let series_id = value_as_string(&item["series_id"]).unwrap_or_else(|| (idx + 1).to_string());
        let name = value_as_string(&item["name"]).unwrap_or_else(|| "Série".to_string());
        let category_id = value_as_string(&item["category_id"]).unwrap_or_else(|| "0".to_string());
        let category_name = cat_map
            .get(category_id.as_str())
            .copied()
            .unwrap_or("Séries")
            .to_string();
        let cover_url = item["cover"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);

        series.push(SeriesItem {
            id: format!("xt_series_{series_id}"),
            name,
            category_id,
            category_name,
            cover_url,
            episodes: Vec::new(),
        });
    }

    Ok(series)
}

/// Fetches and parses all Xtream categories, live channels, VOD movies, and series in parallel.
pub async fn fetch_and_parse_xtream(
    client: &Client,
    base_url: &str,
    username: &str,
    password: &str,
) -> Result<ParsedCatalog, String> {
    let base = base_url.trim_end_matches('/');
    // A password may have symbols that mean something in an address.
    let login = url::form_urlencoded::Serializer::new(String::new())
        .append_pair("username", username)
        .append_pair("password", password)
        .finish();
    let api = |action: &str| format!("{base}/player_api.php?{login}&action={action}");

    let u_live_cats = api("get_live_categories");
    let u_vod_cats = api("get_vod_categories");
    let u_ser_cats = api("get_series_categories");
    let u_live = api("get_live_streams");
    let u_vod = api("get_vod_streams");
    let u_ser = api("get_series");

    let (
        live_cats_res,
        vod_cats_res,
        ser_cats_res,
        live_res,
        vod_res,
        ser_res,
    ) = tokio::join!(
        fetch_text_with_retry(client, &u_live_cats, 2),
        fetch_text_with_retry(client, &u_vod_cats, 2),
        fetch_text_with_retry(client, &u_ser_cats, 2),
        fetch_text_with_retry(client, &u_live, 2),
        fetch_text_with_retry(client, &u_vod, 2),
        fetch_text_with_retry(client, &u_ser, 2),
    );

    let live_cats = live_cats_res
        .ok()
        .and_then(|j| parse_xtream_categories(&j, ContentKind::Live).ok())
        .unwrap_or_default();
    let vod_cats = vod_cats_res
        .ok()
        .and_then(|j| parse_xtream_categories(&j, ContentKind::Movie).ok())
        .unwrap_or_default();
    let ser_cats = ser_cats_res
        .ok()
        .and_then(|j| parse_xtream_categories(&j, ContentKind::SeriesEpisode).ok())
        .unwrap_or_default();

    let channels = parse_xtream_live(&live_res?, base, username, password, &live_cats)?;
    let movies = vod_res
        .ok()
        .and_then(|j| parse_xtream_vod(&j, base, username, password, &vod_cats).ok())
        .unwrap_or_default();
    let series = ser_res
        .ok()
        .and_then(|j| parse_xtream_series(&j, &ser_cats).ok())
        .unwrap_or_default();

    let mut categories = Vec::with_capacity(live_cats.len() + vod_cats.len() + ser_cats.len());
    categories.extend(live_cats);
    categories.extend(vod_cats);
    categories.extend(ser_cats);

    Ok(ParsedCatalog {
        categories,
        channels,
        movies,
        series,
    })
}

struct XtreamCommon {
    stream_id: String,
    name: String,
    category_id: String,
    category_name: String,
    image_url: Option<String>,
}

fn build_category_map(categories: &[Category]) -> HashMap<&str, &str> {
    categories
        .iter()
        .map(|c| (c.id.as_str(), c.name.as_str()))
        .collect()
}

fn extract_xtream_common(
    item: &serde_json::Value,
    idx: usize,
    cat_map: &HashMap<&str, &str>,
    default_name: &str,
    default_cat: &str,
) -> XtreamCommon {
    let stream_id = value_as_string(&item["stream_id"]).unwrap_or_else(|| (idx + 1).to_string());
    // Some providers send a name such as "1917" as a number.
    let name = value_as_string(&item["name"]).unwrap_or_else(|| default_name.to_string());
    let category_id = value_as_string(&item["category_id"]).unwrap_or_else(|| "0".to_string());
    let category_name = cat_map
        .get(category_id.as_str())
        .copied()
        .unwrap_or(default_cat)
        .to_string();
    let image_url = item["stream_icon"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    XtreamCommon {
        stream_id,
        name,
        category_id,
        category_name,
        image_url,
    }
}

/// Parses Xtream category JSON (`get_live_categories`, `get_vod_categories`, `get_series_categories`).
pub fn parse_xtream_categories(json: &str, kind: ContentKind) -> Result<Vec<Category>, String> {
    let raw: Vec<serde_json::Value> =
        serde_json::from_str(json).map_err(|e| format!("invalid xtream categories json: {e}"))?;
    let mut out = Vec::with_capacity(raw.len());
    for item in raw {
        if let (Some(id), Some(name)) = (
            value_as_string(&item["category_id"]),
            value_as_string(&item["category_name"]),
        ) {
            out.push(Category {
                id,
                name,
                kind,
            });
        }
    }
    Ok(out)
}

/// Extracts HLS quality variants (`#EXT-X-STREAM-INF`) from a Master Playlist.
pub fn parse_hls_master_variants(m3u8: &str, base_url: &str) -> Vec<StreamVariant> {
    let mut variants = Vec::new();
    let mut pending_inf: Option<&str> = None;

    for raw_line in m3u8.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXT-X-STREAM-INF:") {
            pending_inf = Some(rest);
        } else if !line.starts_with('#') {
            if let Some(attrs) = pending_inf.take() {
                let bandwidth = parse_hls_attr(attrs, "BANDWIDTH")
                    .and_then(|v| v.parse::<u64>().ok())
                    .unwrap_or(0);
                let (width, height) = parse_hls_attr(attrs, "RESOLUTION")
                    .and_then(|res| {
                        let (w, h) = res.split_once('x')?;
                        Some((w.parse::<u32>().ok()?, h.parse::<u32>().ok()?))
                    })
                    .unwrap_or((0, 0));
                let codecs = parse_hls_attr(attrs, "CODECS").map(|s| s.to_string());
                let resolved = resolve_url(base_url, line);
                let label = if height > 0 {
                    format!("{height}p")
                } else if bandwidth > 0 {
                    format!("{} kbps", bandwidth / 1000)
                } else {
                    "Auto".to_string()
                };

                variants.push(StreamVariant {
                    bandwidth,
                    width,
                    height,
                    codecs,
                    url: resolved,
                    label,
                });
            }
        }
    }

    variants.sort_by(|a, b| b.height.cmp(&a.height).then(b.bandwidth.cmp(&a.bandwidth)));
    variants
}

/// Rewrites segment or child-playlist URLs in an HLS playlist to route through the local Rust proxy.
pub fn rewrite_hls_playlist(m3u8: &str, base_url: &str, proxy_stream_prefix: &str) -> String {
    let mut out = String::with_capacity(m3u8.len() + 256);
    for raw_line in m3u8.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with('#') {
            out.push_str(&rewrite_uri_attribute(line, base_url, proxy_stream_prefix));
        } else {
            out.push_str(&proxied_url(line, base_url, proxy_stream_prefix));
        }
        out.push('\n');
    }
    out
}

fn proxied_url(uri: &str, base_url: &str, proxy_stream_prefix: &str) -> String {
    let abs = resolve_url(base_url, uri);
    let encoded = url::form_urlencoded::byte_serialize(abs.as_bytes()).collect::<String>();
    format!("{proxy_stream_prefix}?target={encoded}")
}

/// Tags such as `EXT-X-KEY`, `EXT-X-MAP` and `EXT-X-MEDIA` carry their own `URI="..."`. Left relative
/// they would resolve against the proxy address and break encrypted, fMP4 and multi-audio streams.
fn rewrite_uri_attribute(line: &str, base_url: &str, proxy_stream_prefix: &str) -> String {
    const MARK: &str = "URI=\"";
    let Some(start) = line.find(MARK).map(|i| i + MARK.len()) else {
        return line.to_string();
    };
    let Some(len) = line[start..].find('"') else {
        return line.to_string();
    };
    let uri = &line[start..start + len];
    if uri.is_empty() || uri.starts_with("data:") || uri.starts_with("skd:") {
        return line.to_string();
    }
    format!(
        "{}{}{}",
        &line[..start],
        proxied_url(uri, base_url, proxy_stream_prefix),
        &line[start + len..]
    )
}

pub fn resolve_url(base_url: &str, relative: &str) -> String {
    if relative.starts_with("http://") || relative.starts_with("https://") {
        return relative.to_string();
    }
    Url::parse(base_url)
        .and_then(|b| b.join(relative))
        .map(|u| u.to_string())
        .unwrap_or_else(|_| relative.to_string())
}

fn extract_attr(line: &str, key: &str) -> Option<String> {
    let pattern = format!("{key}=\"");
    let start = line.find(&pattern)? + pattern.len();
    let end = line[start..].find('"')?;
    Some(line[start..start + end].trim().to_string())
}

fn parse_hls_attr<'a>(attrs: &'a str, key: &str) -> Option<&'a str> {
    let mut rest = attrs;
    while !rest.is_empty() {
        if let Some(after_key) = rest.strip_prefix(key).and_then(|r| r.strip_prefix('=')) {
            if let Some(quoted) = after_key.strip_prefix('"') {
                let end = quoted.find('"')?;
                return Some(&quoted[..end]);
            }
            let end = after_key.find(',').unwrap_or(after_key.len());
            return Some(after_key[..end].trim());
        }
        // Advance past next comma (respecting quotes)
        let mut in_quotes = false;
        let mut split_at = rest.len();
        for (i, ch) in rest.char_indices() {
            match ch {
                '"' => in_quotes = !in_quotes,
                ',' if !in_quotes => {
                    split_at = i + 1;
                    break;
                }
                _ => {}
            }
        }
        rest = rest[split_at..].trim_start();
    }
    None
}

fn value_as_string(v: &serde_json::Value) -> Option<String> {
    match v {
        serde_json::Value::String(s) => {
            let t = s.trim();
            if t.is_empty() { None } else { Some(t.to_string()) }
        }
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

fn slugify(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut prev_dash = false;
    for ch in input.chars().flat_map(|c| c.to_lowercase()) {
        if ch.is_ascii_alphanumeric() {
            out.push(ch);
            prev_dash = false;
        } else if !prev_dash && !out.is_empty() {
            out.push('_');
            prev_dash = true;
        }
    }
    out.trim_end_matches('_').to_string()
}

/// Summary of an incremental differential sync against the previous local catalog manifest.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyncDeltaStats {
    pub live: usize,
    pub movies: usize,
    pub series: usize,
    pub upserts: usize,
    pub deletes: usize,
    pub unchanged: usize,
}

fn sanitize_tsv(s: &str) -> String {
    s.replace(['\t', '\n', '\r'], " ")
}

fn fnv1a_64(parts: &[&str]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    for part in parts {
        for &b in part.as_bytes() {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
        hash ^= 0xff;
        hash = hash.wrapping_mul(0x100000001b3);
    }
    hash
}

/// Computes a server-agnostic differential TSV (`U\t...` for added/updated, `D\t...` for removed)
/// by comparing `catalog` against `manifest_path`, and atomically updates `manifest_path`.
pub fn write_catalog_delta_tsv(
    catalog: &ParsedCatalog,
    base_url: &str,
    username: &str,
    password: &str,
    manifest_path: &str,
    output_path: &str,
) -> Result<SyncDeltaStats, String> {
    use std::io::{BufRead, BufReader, BufWriter, Write};
    use std::path::Path;

    let mut previous: HashMap<(String, String), u64> = HashMap::new();
    if let Ok(file) = std::fs::File::open(manifest_path) {
        let reader = BufReader::new(file);
        for line in reader.lines().map_while(Result::ok) {
            if line.starts_with('#') || line.is_empty() {
                continue;
            }
            let mut parts = line.splitn(3, '\t');
            if let (Some(kind), Some(url), Some(hex)) = (parts.next(), parts.next(), parts.next()) {
                if let Ok(h) = u64::from_str_radix(hex.trim(), 16) {
                    previous.insert((kind.to_string(), url.to_string()), h);
                }
            }
        }
    }

    if let Some(parent) = Path::new(manifest_path).parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let tmp_manifest = format!("{manifest_path}.tmp");
    let out_file = std::fs::File::create(output_path).map_err(|e| e.to_string())?;
    let mut out = BufWriter::new(out_file);
    let man_file = std::fs::File::create(&tmp_manifest).map_err(|e| e.to_string())?;
    let mut man = BufWriter::new(man_file);

    let mut upserts = 0usize;
    let mut unchanged = 0usize;
    let base = base_url.trim_end_matches('/');

    let mut process = |kind: &str, cat: &str, name: &str, cover: &str, url_key: &str, rel: &str| -> std::io::Result<()> {
        let cat_s = sanitize_tsv(cat);
        let name_s = sanitize_tsv(name);
        let cover_s = sanitize_tsv(cover);
        let url_s = sanitize_tsv(url_key);
        let rel_s = sanitize_tsv(rel);
        // Films and series are found by their address, and a new hash would write them all again.
        let hash = if kind == "live" {
            fnv1a_64(&[&cat_s, &name_s, &cover_s, &rel_s])
        } else {
            fnv1a_64(&[&cat_s, &name_s, &cover_s])
        };
        writeln!(man, "{kind}\t{url_s}\t{hash:016x}")?;
        let key = (kind.to_string(), url_s.clone());
        if previous.remove(&key) == Some(hash) {
            unchanged += 1;
        } else {
            upserts += 1;
            writeln!(out, "U\t{kind}\t{cat_s}\t{name_s}\t{cover_s}\t{url_s}\t{rel_s}")?;
        }
        Ok(())
    };

    for ch in &catalog.channels {
        // The guide knows the channel by this, and not by the number of its stream.
        let rel = ch.epg_id.as_deref().unwrap_or("");
        process(
            "live",
            &ch.category_name,
            &ch.name,
            ch.logo_url.as_deref().unwrap_or(""),
            &ch.stream_url,
            rel,
        )
        .map_err(|e| e.to_string())?;
    }
    for s in &catalog.series {
        let rel = s.id.strip_prefix("xt_series_").unwrap_or(&s.id);
        let url_key = format!("{base}/series/{username}/{password}/{rel}");
        process(
            "series",
            &s.category_name,
            &s.name,
            s.cover_url.as_deref().unwrap_or(""),
            &url_key,
            rel,
        )
        .map_err(|e| e.to_string())?;
    }
    for m in &catalog.movies {
        let rel = m.id.strip_prefix("xt_vod_").unwrap_or(&m.id);
        process(
            "vod",
            &m.category_name,
            &m.name,
            m.cover_url.as_deref().unwrap_or(""),
            &m.stream_url,
            rel,
        )
        .map_err(|e| e.to_string())?;
    }

    // A provider that fails to answer looks like one without films or series: the whole kind going
    // away at once must not erase what the person already has.
    let mut deletes = 0;
    for ((kind, url_key), hash) in previous {
        let answered = match kind.as_str() {
            "live" => !catalog.channels.is_empty(),
            "series" => !catalog.series.is_empty(),
            _ => !catalog.movies.is_empty(),
        };
        if answered {
            deletes += 1;
            writeln!(out, "D\t{kind}\t{url_key}")
        } else {
            writeln!(man, "{kind}\t{url_key}\t{hash:016x}")
        }
        .map_err(|e| e.to_string())?;
    }

    out.flush().map_err(|e| e.to_string())?;
    man.flush().map_err(|e| e.to_string())?;
    drop(man);
    std::fs::rename(&tmp_manifest, manifest_path).map_err(|e| e.to_string())?;

    Ok(SyncDeltaStats {
        live: catalog.channels.len(),
        movies: catalog.movies.len(),
        series: catalog.series.len(),
        upserts,
        deletes,
        unchanged,
    })
}

#[cfg(test)]
mod delta_tests {
    use super::*;

    fn sample_catalog(extra_movie: bool, rename_live: bool) -> ParsedCatalog {
        let mut movies = vec![VodItem {
            id: "xt_vod_10".to_string(),
            name: "Filme A".to_string(),
            category_id: "1".to_string(),
            category_name: "Filmes".to_string(),
            cover_url: Some("http://img/a.jpg".to_string()),
            stream_url: "http://srv/movie/u/p/10.mp4".to_string(),
            container_ext: "mp4".to_string(),
            duration_ms: 0,
        }];
        if extra_movie {
            movies.push(VodItem {
                id: "xt_vod_11".to_string(),
                name: "Filme B".to_string(),
                category_id: "1".to_string(),
                category_name: "Filmes".to_string(),
                cover_url: None,
                stream_url: "http://srv/movie/u/p/11.mp4".to_string(),
                container_ext: "mp4".to_string(),
                duration_ms: 0,
            });
        }
        ParsedCatalog {
            categories: vec![],
            channels: vec![Channel {
                id: "xt_live_1".to_string(),
                number: 1,
                name: if rename_live { "Canal 1 HD" } else { "Canal 1" }.to_string(),
                category_id: "1".to_string(),
                category_name: "Abertos".to_string(),
                logo_url: None,
                stream_url: "http://srv/live/u/p/1.m3u8".to_string(),
                epg_now: None,
                epg_id: Some("canal1.br".to_string()),
            }],
            movies,
            series: vec![SeriesItem {
                id: "xt_series_55".to_string(),
                name: "Serie X".to_string(),
                category_id: "2".to_string(),
                category_name: "Drama".to_string(),
                cover_url: None,
                episodes: vec![],
            }],
        }
    }

    #[test]
    fn delta_sync_skips_unchanged_and_tracks_add_update_delete() {
        let dir = std::env::temp_dir().join(format!("kodo_delta_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let manifest = dir.join("test.manifest").to_string_lossy().to_string();
        let out = dir.join("delta.tsv").to_string_lossy().to_string();

        // 1. Initial sync -> 4 upserts, 0 deletes, 0 unchanged
        let s1 = write_catalog_delta_tsv(&sample_catalog(true, false), "http://srv", "u", "p", &manifest, &out).unwrap();
        assert_eq!(s1.upserts, 4);
        assert_eq!(s1.deletes, 0);
        assert_eq!(s1.unchanged, 0);

        // 2. Identical sync -> 0 upserts, 0 deletes, 4 unchanged
        let s2 = write_catalog_delta_tsv(&sample_catalog(true, false), "http://srv", "u", "p", &manifest, &out).unwrap();
        assert_eq!(s2.upserts, 0);
        assert_eq!(s2.deletes, 0);
        assert_eq!(s2.unchanged, 4);
        assert_eq!(std::fs::read_to_string(&out).unwrap(), "");

        // 3. Rename live + remove extra movie -> 1 upsert, 1 delete, 2 unchanged
        let s3 = write_catalog_delta_tsv(&sample_catalog(false, true), "http://srv", "u", "p", &manifest, &out).unwrap();
        assert_eq!(s3.upserts, 1);
        assert_eq!(s3.deletes, 1);
        assert_eq!(s3.unchanged, 2);
        let delta_text = std::fs::read_to_string(&out).unwrap();
        assert!(delta_text.contains("U\tlive\tAbertos\tCanal 1 HD\t\thttp://srv/live/u/p/1.m3u8\tcanal1.br"));
        assert!(delta_text.contains("D\tvod\thttp://srv/movie/u/p/11.mp4"));

        // 4. Films did not come this time -> they stay, and nothing changes when they are back
        let mut no_films = sample_catalog(false, true);
        no_films.movies.clear();
        let s4 = write_catalog_delta_tsv(&no_films, "http://srv", "u", "p", &manifest, &out).unwrap();
        assert_eq!((s4.upserts, s4.deletes), (0, 0));
        let s5 = write_catalog_delta_tsv(&sample_catalog(false, true), "http://srv", "u", "p", &manifest, &out).unwrap();
        assert_eq!((s5.upserts, s5.deletes, s5.unchanged), (0, 0, 3));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
