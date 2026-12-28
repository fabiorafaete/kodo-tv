//! The person's library as shown on the TV: a compact, read-mostly copy of what the app has stored.

use std::collections::HashMap;
use std::io::BufRead;

use serde::Serialize;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    Live,
    Movie,
    Series,
    Episode,
}

impl Kind {
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "live" => Some(Self::Live),
            "movie" => Some(Self::Movie),
            "series" => Some(Self::Series),
            "episode" => Some(Self::Episode),
            _ => None,
        }
    }
}

/// `url` and `user_agent` never leave the phone: they usually carry the person's IPTV password.
#[derive(Debug, Clone, Serialize)]
pub struct TvItem {
    pub id: String,
    pub kind: Kind,
    pub name: String,
    pub category: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub logo: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub number: Option<u32>,
    pub favorite: bool,
    pub position_ms: u64,
    pub duration_ms: u64,
    /// How the TV should play it: `hls`, `ts` or `file`.
    pub format: &'static str,
    #[serde(skip)]
    pub url: String,
    #[serde(skip)]
    pub user_agent: Option<String>,
    #[serde(skip)]
    search_key: String,
}

impl TvItem {
    pub fn new(id: String, kind: Kind, name: String, category: String, url: String) -> Self {
        Self {
            search_key: search_key(&name),
            format: format_of(&url, kind),
            id,
            kind,
            name,
            category,
            logo: None,
            number: None,
            favorite: false,
            position_ms: 0,
            duration_ms: 0,
            url,
            user_agent: None,
        }
    }
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct CategoryCount {
    pub name: String,
    pub count: usize,
}

#[derive(Debug, Default)]
pub struct TvLibrary {
    items: Vec<TvItem>,
    index: HashMap<String, usize>,
    /// Ids in the order they were last watched.
    continue_ids: Vec<String>,
    pub accent: Option<String>,
}

#[derive(Debug, Default)]
pub struct Filter<'a> {
    pub kind: Option<Kind>,
    pub category: Option<&'a str>,
    pub query: Option<&'a str>,
    pub favorites: bool,
}

impl TvLibrary {
    /// Reads the tab separated export written by the app:
    /// `A <accent>` | `I kind id fav position category title cover url user_agent` | `C id`
    pub fn from_reader(reader: impl BufRead) -> Self {
        let mut library = Self::default();
        let mut next_number = 1;
        for line in reader.lines().map_while(Result::ok) {
            let f: Vec<&str> = line.split('\t').collect();
            match f.as_slice() {
                ["A", accent] => library.accent = Some(accent.to_string()),
                ["C", id] => library.continue_ids.push(id.to_string()),
                ["I", kind, id, fav, position, category, title, cover, url, ua] => {
                    let Some(kind) = Kind::parse(kind) else {
                        continue;
                    };
                    let mut item = TvItem::new(
                        id.to_string(),
                        kind,
                        title.to_string(),
                        category.to_string(),
                        url.to_string(),
                    );
                    item.logo = (!cover.is_empty()).then(|| cover.to_string());
                    item.user_agent = (!ua.is_empty()).then(|| ua.to_string());
                    item.favorite = *fav == "1";
                    item.position_ms = position.parse().unwrap_or(0);
                    if kind == Kind::Live {
                        item.number = Some(next_number);
                        next_number += 1;
                    }
                    library.insert(item);
                }
                _ => {}
            }
        }
        library
    }

    pub fn insert(&mut self, item: TvItem) {
        match self.index.get(&item.id) {
            Some(&i) => self.items[i] = item,
            None => {
                self.index.insert(item.id.clone(), self.items.len());
                self.items.push(item);
            }
        }
    }

    /// Moves over already opened episodes whose series still exists.
    pub fn adopt_episodes(&mut self, previous: &mut TvLibrary) {
        let continuing = std::mem::take(&mut previous.continue_ids);
        for item in std::mem::take(&mut previous.items) {
            let series = item.id.split_once('e').map(|(series, _)| series);
            if item.kind == Kind::Episode && series.is_some_and(|s| self.index.contains_key(s)) {
                if continuing.contains(&item.id) {
                    self.continue_ids.insert(0, item.id.clone());
                }
                self.insert(item);
            }
        }
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn get(&self, id: &str) -> Option<&TvItem> {
        self.index.get(id).map(|&i| &self.items[i])
    }

    pub fn get_mut(&mut self, id: &str) -> Option<&mut TvItem> {
        self.index.get(id).map(|&i| &mut self.items[i])
    }

    pub fn by_number(&self, number: u32) -> Option<&TvItem> {
        self.items.iter().find(|i| i.number == Some(number))
    }

    pub fn count(&self, kind: Kind) -> usize {
        self.items.iter().filter(|i| i.kind == kind).count()
    }

    pub fn categories(&self, kind: Kind) -> Vec<CategoryCount> {
        let mut order: Vec<CategoryCount> = Vec::new();
        let mut seen: HashMap<&str, usize> = HashMap::new();
        for item in self.items.iter().filter(|i| i.kind == kind) {
            match seen.get(item.category.as_str()) {
                Some(&i) => order[i].count += 1,
                None => {
                    seen.insert(&item.category, order.len());
                    order.push(CategoryCount {
                        name: item.category.clone(),
                        count: 1,
                    });
                }
            }
        }
        order
    }

    pub fn select(&self, filter: &Filter, offset: usize, limit: usize) -> (usize, Vec<TvItem>) {
        let terms: Vec<String> = filter
            .query
            .map(|q| search_key(q).split_whitespace().map(str::to_string).collect())
            .unwrap_or_default();
        let mut total = 0;
        let mut page = Vec::new();
        for item in &self.items {
            let matches = item.kind != Kind::Episode
                && filter.kind.map_or(true, |k| k == item.kind)
                && filter.category.map_or(true, |c| c == item.category)
                && (!filter.favorites || item.favorite)
                && terms.iter().all(|t| item.search_key.contains(t));
            if matches {
                if total >= offset && page.len() < limit {
                    page.push(item.clone());
                }
                total += 1;
            }
        }
        (total, page)
    }

    pub fn continue_watching(&self) -> Vec<TvItem> {
        self.continue_ids
            .iter()
            .filter_map(|id| self.get(id))
            .cloned()
            .collect()
    }

    /// Stores progress. Finished titles leave "continue watching".
    pub fn update_progress(&mut self, id: &str, position_ms: u64, duration_ms: u64) -> bool {
        let Some(item) = self.get_mut(id) else {
            return false;
        };
        if item.kind == Kind::Live {
            return false;
        }
        let finished = duration_ms > 0 && position_ms as f64 / duration_ms as f64 >= 0.92;
        item.position_ms = if finished { 0 } else { position_ms };
        item.duration_ms = duration_ms;
        self.continue_ids.retain(|other| other != id);
        if !finished {
            self.continue_ids.insert(0, id.to_string());
            self.continue_ids.truncate(20);
        }
        true
    }
}

fn format_of(url: &str, kind: Kind) -> &'static str {
    let path = url.split(['?', '|']).next().unwrap_or_default().to_ascii_lowercase();
    let is_file = [".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v"]
        .iter()
        .any(|ext| path.ends_with(ext));
    if path.contains(".m3u8") {
        "hls"
    } else if path.ends_with(".ts") || (kind == Kind::Live && !is_file) {
        "ts"
    } else {
        "file"
    }
}

/// Lower-cased and without accents, so "acao" finds "Ação".
fn search_key(value: &str) -> String {
    value
        .chars()
        .flat_map(char::to_lowercase)
        .map(|c| match c {
            'á' | 'à' | 'â' | 'ã' | 'ä' => 'a',
            'é' | 'è' | 'ê' | 'ë' => 'e',
            'í' | 'ì' | 'î' | 'ï' => 'i',
            'ó' | 'ò' | 'ô' | 'õ' | 'ö' => 'o',
            'ú' | 'ù' | 'û' | 'ü' => 'u',
            'ç' => 'c',
            'ñ' => 'n',
            other => other,
        })
        .collect()
}

/// Reads `get_series_info`, whose `episodes` may be a map of seasons or a list of lists.
/// `series_url` is the app's own address for the series: `<server>/series/<user>/<password>/<id>`.
pub fn parse_episodes(json: &str, series: &TvItem) -> Vec<TvItem> {
    let Ok(root) = serde_json::from_str::<serde_json::Value>(json) else {
        return Vec::new();
    };
    let Some((folder, _)) = series.url.rsplit_once('/') else {
        return Vec::new();
    };
    let seasons: Vec<&serde_json::Value> = match &root["episodes"] {
        serde_json::Value::Object(map) => map.values().collect(),
        serde_json::Value::Array(list) => list.iter().collect(),
        _ => Vec::new(),
    };
    let text = |v: &serde_json::Value| match v {
        serde_json::Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    };
    let mut episodes: Vec<(u32, u32, TvItem)> = seasons
        .into_iter()
        .filter_map(|s| s.as_array())
        .flatten()
        .filter_map(|e| {
            let id = text(&e["id"])?;
            let ext = text(&e["container_extension"]).unwrap_or_else(|| "mp4".into());
            let number = |k: &str| text(&e[k]).and_then(|v| v.parse::<u32>().ok()).unwrap_or(0);
            let (season, episode) = (number("season"), number("episode_num"));
            let title = text(&e["title"]).unwrap_or_else(|| format!("Episódio {episode}"));
            let mut item = TvItem::new(
                format!("{}e{id}", series.id),
                Kind::Episode,
                title,
                format!("Temporada {season}"),
                format!("{folder}/{id}.{ext}"),
            );
            item.logo = text(&e["info"]["movie_image"]).or_else(|| series.logo.clone());
            item.number = Some(episode);
            item.duration_ms = text(&e["info"]["duration_secs"])
                .and_then(|v| v.parse::<u64>().ok())
                .unwrap_or(0)
                * 1000;
            item.user_agent = series.user_agent.clone();
            Some((season, episode, item))
        })
        .collect();
    episodes.sort_by_key(|(season, episode, _)| (*season, *episode));
    episodes.into_iter().map(|(_, _, item)| item).collect()
}

/// `<server>/series/<user>/<password>/<id>` -> the matching `get_series_info` address.
pub fn series_info_url(series_url: &str) -> Option<String> {
    let (rest, id) = series_url.trim_end_matches('/').rsplit_once('/')?;
    let (rest, password) = rest.rsplit_once('/')?;
    let (rest, username) = rest.rsplit_once('/')?;
    let base = rest.strip_suffix("/series")?;
    Some(format!(
        "{base}/player_api.php?username={username}&password={password}&action=get_series_info&series_id={id}"
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> TvLibrary {
        TvLibrary::from_reader(
            "A\t#ff8800\n\
             I\tlive\tc1\t1\t0\tNotícias\tCanal Ação\t\thttp://s/live/u/p/1.m3u8\tMeuUA\n\
             I\tlive\tc2\t0\t0\tEsportes\tGol TV\t\thttp://s/live/u/p/2.m3u8\t\n\
             I\tmovie\tc3\t0\t45000\tDrama\tO Filme\thttp://i/3.jpg\thttp://s/movie/u/p/3.mkv\t\n\
             I\tseries\tc4\t0\t0\tDrama\tA Série\t\thttp://s/series/u/p/30\t\n\
             linha quebrada\n\
             C\tc3\n"
                .as_bytes(),
        )
    }

    #[test]
    fn loads_filters_and_searches_without_accents() {
        let lib = sample();
        assert_eq!(lib.len(), 4);
        assert_eq!(lib.accent.as_deref(), Some("#ff8800"));
        assert_eq!(lib.by_number(2).unwrap().id, "c2");
        assert_eq!(lib.get("c1").unwrap().user_agent.as_deref(), Some("MeuUA"));
        let search = Filter { query: Some("ACAO canal"), ..Default::default() };
        assert_eq!(lib.select(&search, 0, 10).1[0].id, "c1");
        let live = Filter { kind: Some(Kind::Live), ..Default::default() };
        let (total, page) = lib.select(&live, 1, 1);
        assert_eq!((total, page[0].id.as_str()), (2, "c2"));
        assert_eq!(lib.categories(Kind::Live).len(), 2);
    }

    #[test]
    fn never_serializes_the_stream_address() {
        let json = serde_json::to_string(sample().get("c1").unwrap()).unwrap();
        assert!(!json.contains("http://s/"), "{json}");
        assert!(!json.contains("MeuUA"));
    }

    #[test]
    fn progress_moves_and_finishes() {
        let mut lib = sample();
        assert_eq!(lib.continue_watching()[0].position_ms, 45_000);
        assert!(lib.update_progress("c3", 60_000, 100_000));
        assert_eq!(lib.get("c3").unwrap().position_ms, 60_000);
        lib.update_progress("c3", 95_000, 100_000);
        assert!(lib.continue_watching().is_empty());
        assert!(!lib.update_progress("c1", 1, 1));
    }

    #[test]
    fn reloading_keeps_the_episode_being_watched() {
        let mut old = sample();
        let json = r#"{"episodes":[[{"id":"8","episode_num":1,"season":1}]]}"#;
        let episode = parse_episodes(json, old.get("c4").unwrap()).remove(0);
        let id = episode.id.clone();
        old.insert(episode);
        old.update_progress(&id, 20_000, 100_000);
        let mut new = sample();
        new.adopt_episodes(&mut old);
        assert_eq!(new.get(&id).unwrap().position_ms, 20_000);
        assert_eq!(new.continue_watching()[0].id, id);
        assert_eq!(new.len(), 5);
    }

    #[test]
    fn reads_episodes_in_both_shapes() {
        let lib = sample();
        let series = lib.get("c4").unwrap();
        assert_eq!(
            series_info_url(&series.url).unwrap(),
            "http://s/player_api.php?username=u&password=p&action=get_series_info&series_id=30"
        );
        let map = r#"{"episodes":{"2":[{"id":"9","episode_num":1,"season":2,"title":"B"}],"1":[{"id":8,"episode_num":"1","season":1,"title":"A","container_extension":"mkv"}]}}"#;
        let list = r#"{"episodes":[[{"id":"8","episode_num":1,"season":1,"title":"A"}]]}"#;
        let eps = parse_episodes(map, series);
        assert_eq!(eps[0].url, "http://s/series/u/p/8.mkv");
        assert_eq!(eps[1].category, "Temporada 2");
        assert_eq!(parse_episodes(list, series).len(), 1);
        assert!(parse_episodes("nada", series).is_empty());
    }
}
