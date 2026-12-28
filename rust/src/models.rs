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

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TvCapabilities {
    pub label: String,
    pub max_width: u32,
    pub max_height: u32,
    pub supported_codecs: Vec<String>,
}

impl Default for TvCapabilities {
    fn default() -> Self {
        Self {
            label: "Smart TV (1080p)".to_string(),
            max_width: 1920,
            max_height: 1080,
            supported_codecs: vec!["avc1".to_string(), "mp4a".to_string(), "h264".to_string()],
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ContinueWatchingEntry {
    pub id: String,
    pub kind: ContentKind,
    pub title: String,
    pub subtitle: Option<String>,
    pub logo_url: Option<String>,
    pub stream_url: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub series_id: Option<String>,
    pub season: Option<u32>,
    pub episode_num: Option<u32>,
    pub updated_at_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum TvSyncEvent {
    NowPlaying {
        id: String,
        kind: ContentKind,
        title: String,
        number: Option<u32>,
        stream_path: String,
        position_ms: u64,
        quality_label: String,
    },
    PlaybackPaused {
        id: String,
        position_ms: u64,
    },
    QualityChanged {
        preferred_height: Option<u32>,
        selected_label: String,
    },
    ContinueUpdated {
        items: Vec<ContinueWatchingEntry>,
    },
    LibraryUpdated,
}
