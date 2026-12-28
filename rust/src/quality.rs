use crate::models::{StreamVariant, TvCapabilities};

/// Selects the best stream variant compatible with the TV's hardware/browser capabilities
/// and optional user-selected target height (e.g. `Some(720)` or `None` for Auto).
pub fn select_best_variant<'a>(
    variants: &'a [StreamVariant],
    tv: &TvCapabilities,
    preferred_height: Option<u32>,
) -> Option<&'a StreamVariant> {
    if variants.is_empty() {
        return None;
    }

    let compatible: Vec<&StreamVariant> = variants
        .iter()
        .filter(|v| is_compatible_with_tv(v, tv))
        .collect();

    let pool = if compatible.is_empty() {
        // Fallback to all variants if metadata was missing/strict
        variants.iter().collect::<Vec<_>>()
    } else {
        compatible
    };

    if let Some(target_h) = preferred_height {
        // Prefer highest variant <= target_h; otherwise smallest variant above target_h
        let under_or_eq = pool
            .iter()
            .copied()
            .filter(|v| v.height == 0 || v.height <= target_h)
            .max_by_key(|v| (v.height, v.bandwidth));
        if under_or_eq.is_some() {
            return under_or_eq;
        }
        return pool
            .into_iter()
            .min_by_key(|v| (v.height, v.bandwidth));
    }

    // Auto: highest compatible resolution & bandwidth
    pool.into_iter()
        .max_by_key(|v| (v.height, v.bandwidth))
}

fn is_compatible_with_tv(variant: &StreamVariant, tv: &TvCapabilities) -> bool {
    if variant.height > 0 && tv.max_height > 0 && variant.height > tv.max_height {
        return false;
    }
    if variant.width > 0 && tv.max_width > 0 && variant.width > tv.max_width {
        return false;
    }
    if let Some(codecs) = &variant.codecs {
        if !tv.supported_codecs.is_empty() {
            let lower = codecs.to_ascii_lowercase();
            let has_supported_video = tv
                .supported_codecs
                .iter()
                .any(|c| lower.contains(&c.to_ascii_lowercase()));
            if !has_supported_video {
                return false;
            }
        }
    }
    true
}
