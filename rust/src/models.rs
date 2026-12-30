use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ContentKind {
    Live,
    Movie,
    SeriesEpisode,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Category {
    pub id: String,
    pub name: String,
    pub kind: ContentKind,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Channel {
    pub id: String,
    pub number: u32,
    pub name: String,
    pub category_id: String,
    pub category_name: String,
    pub logo_url: Option<String>,
    pub stream_url: String,
    pub epg_now: Option<String>,
    /// What the guide calls this channel. The several qualities of one channel share it.
    #[serde(default)]
    pub epg_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct VodItem {
    pub id: String,
    pub name: String,
    pub category_id: String,
    pub category_name: String,
    pub cover_url: Option<String>,
    pub stream_url: String,
    pub container_ext: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Episode {
    pub id: String,
    pub series_id: String,
    pub season: u32,
    pub episode_num: u32,
    pub title: String,
    pub stream_url: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct SeriesItem {
    pub id: String,
    pub name: String,
    pub category_id: String,
    pub category_name: String,
    pub cover_url: Option<String>,
    pub episodes: Vec<Episode>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ParsedCatalog {
    pub categories: Vec<Category>,
    pub channels: Vec<Channel>,
    pub movies: Vec<VodItem>,
    pub series: Vec<SeriesItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct StreamVariant {
    pub bandwidth: u64,
    pub width: u32,
    pub height: u32,
    pub codecs: Option<String>,
    pub url: String,
    pub label: String,
}
