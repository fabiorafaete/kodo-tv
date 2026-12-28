use std::collections::HashMap;

use crate::models::{ContentKind, ContinueWatchingEntry, SeriesItem};

const MIN_RESUME_POSITION_MS: u64 = 10_000;
const COMPLETION_THRESHOLD: f64 = 0.92;

/// Smart Netflix-style "Continue Watching" store shared between phone and TV.
#[derive(Debug, Default)]
pub struct ContinueWatchingStore {
    entries: HashMap<String, ContinueWatchingEntry>,
}

impl ContinueWatchingStore {
    pub fn new() -> Self {
        Self::default()
    }

    /// Updates playback progress for a movie or series episode.
    /// - Ignores accidental opens (< 10s on items > 60s) unless already tracked.
    /// - Marks finished at >= 92% and automatically queues the next episode for series.
    pub fn update_progress(
        &mut self,
        entry: ContinueWatchingEntry,
        series_catalog: &[SeriesItem],
    ) {
        if entry.kind == ContentKind::Live {
            return;
        }
        let is_tracked = self.entries.contains_key(&entry.id);
        if !is_tracked && entry.duration_ms > 60_000 && entry.position_ms < MIN_RESUME_POSITION_MS {
            return;
        }

        let progress = if entry.duration_ms > 0 {
            entry.position_ms as f64 / entry.duration_ms as f64
        } else {
            0.0
        };

        if progress >= COMPLETION_THRESHOLD {
            self.entries.remove(&entry.id);
            if entry.kind == ContentKind::SeriesEpisode {
                if let Some(next_ep) = find_next_episode(&entry, series_catalog) {
                    self.entries.insert(next_ep.id.clone(), next_ep);
                }
            }
            return;
        }

        self.entries.insert(entry.id.clone(), entry);
    }

    /// Returns items sorted from most recently watched to oldest.
    pub fn list_sorted(&self) -> Vec<ContinueWatchingEntry> {
        let mut items: Vec<ContinueWatchingEntry> = self.entries.values().cloned().collect();
        items.sort_by(|a, b| b.updated_at_ms.cmp(&a.updated_at_ms));
        items
    }

    pub fn remove(&mut self, id: &str) -> bool {
        self.entries.remove(id).is_some()
    }

    pub fn reset(&mut self, id: &str) -> bool {
        if let Some(item) = self.entries.get_mut(id) {
            item.position_ms = 0;
            return true;
        }
        false
    }
}

fn find_next_episode(
    current: &ContinueWatchingEntry,
    series_catalog: &[SeriesItem],
) -> Option<ContinueWatchingEntry> {
    let series_id = current.series_id.as_deref()?;
    let series = series_catalog.iter().find(|s| s.id == series_id)?;
    let mut episodes = series.episodes.clone();
    episodes.sort_by_key(|e| (e.season, e.episode_num));

    let current_idx = episodes.iter().position(|e| {
        e.id == current.id
            || (Some(e.season) == current.season && Some(e.episode_num) == current.episode_num)
    })?;

    let next = episodes.get(current_idx + 1)?;
    Some(ContinueWatchingEntry {
        id: next.id.clone(),
        kind: ContentKind::SeriesEpisode,
        title: series.name.clone(),
        subtitle: Some(format!("T{} E{} - {}", next.season, next.episode_num, next.title)),
        logo_url: series.cover_url.clone(),
        stream_url: next.stream_url.clone(),
        position_ms: 0,
        duration_ms: next.duration_ms,
        series_id: Some(series.id.clone()),
        season: Some(next.season),
        episode_num: Some(next.episode_num),
        updated_at_ms: current.updated_at_ms + 1,
    })
}
