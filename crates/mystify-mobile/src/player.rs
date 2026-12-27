//! Snapshots of Mystify's native Rust player for the Android interface.

use mystify_core::catalog::Track;
use mystify_core::util::now_ms;
use mystify_player::{PlayerState, RepeatMode, UpcomingSource};
use serde_json::{json, Value};

/// A fixed label the interface has words for. Raw player errors never cross JNI.
pub fn error_label(error: &str) -> &'static str {
    let text = error.to_ascii_lowercase();
    if text.contains("rate-limit") || text.contains("rate limit") || text.contains("429") || text.contains("license") {
        "native_license"
    } else if text.contains("signed out")
        || text.contains("401")
        || text.contains("missing token")
        || ((text.contains("token") || text.contains("login"))
            && (text.contains("expired") || text.contains("invalid") || text.contains("revoked") || text.contains("denied")))
    {
        "signed_out"
    } else if text.contains("403") || text.contains("forbidden") || text.contains("restricted") || text.contains("not available") || text.contains("not playable") {
        "native_restricted"
    } else {
        "native_failed"
    }
}

fn song(track: &Track, queued: bool) -> Value {
    let artist = if track.artist_names.is_empty() {
        track.artists.iter().map(|a| a.name.as_str()).filter(|n| !n.is_empty()).collect::<Vec<_>>().join(", ")
    } else {
        track.artist_names.clone()
    };
    json!({
        "uri": &track.uri,
        "uid": "",
        "title": &track.title,
        "artist": artist,
        "image": track.art.pick(640).unwrap_or_default(),
        "queued": queued,
    })
}

fn player_value(state: &PlayerState, clock_ms: i64) -> Option<Value> {
    let now = state.now_playing.as_ref()?;
    let duration = if state.duration_ms > 0 { state.duration_ms } else { now.duration_ms };
    let next: Vec<Value> = state
        .upcoming
        .iter()
        .take(50)
        .map(|item| song(&item.track, matches!(item.source, UpcomingSource::UserQueue(_))))
        .collect();
    Some(json!({
        "context_uri": &state.context_uri,
        "context_title": &state.context_label,
        "song": song(now, false),
        "album_uri": now.album.as_ref().map(|a| a.uri.as_str()).unwrap_or(""),
        "artist_uri": now.artists.first().map(|a| a.uri.as_str()).unwrap_or(""),
        "next": next,
        "playing": state.playing && !state.paused,
        "buffering": state.audio_loading,
        "position_ms": state.position_ms,
        "as_of_ms": clock_ms,
        "duration_ms": duration,
        "speed": 1.0,
        "shuffle": state.shuffle,
        "repeat_context": matches!(state.repeat, RepeatMode::Context),
        "repeat_track": matches!(state.repeat, RepeatMode::Track),
        "can_seek": duration > 0,
        "can_skip_next": !state.upcoming.is_empty(),
        "can_skip_prev": true,
    }))
}

/// `{ player, error, error_serial }`, or null before the player exists.
pub fn state_value_at(state: Option<&PlayerState>, clock_ms: i64) -> Value {
    let Some(state) = state else { return Value::Null };
    json!({
        "player": player_value(state, clock_ms),
        "error": state.error.as_deref().map(error_label),
        "error_serial": state.error_serial,
        "volume": state.volume,
        "format_label": &state.format_label,
    })
}

pub fn state_value(state: Option<&PlayerState>) -> Value {
    state_value_at(state, now_ms() as i64)
}

#[cfg(test)]
mod tests {
    use super::*;
    use mystify_core::catalog::{AlbumRef, ArtistRef, ImageSet, ImageSource};
    use mystify_player::{UpcomingItem, UpcomingSource};
    use std::sync::Arc;

    fn track(uri: &str, title: &str) -> Track {
        let art = ImageSet {
            sources: vec![ImageSource { url: format!("https://i.scdn.co/image/{uri}"), width: Some(640), height: Some(640) }],
        };
        Track {
            uri: uri.into(),
            title: title.into(),
            artists: vec![ArtistRef { uri: "spotify:artist:a".into(), name: "Nova Vale".into() }],
            artist_names: "Nova Vale".into(),
            album: Some(AlbumRef { uri: "spotify:album:b".into(), name: "Tides".into() }),
            duration_ms: 200_000,
            art,
            playable: true,
            ..Default::default()
        }
    }

    #[test]
    fn license_errors_become_a_label_without_the_original_text() {
        assert_eq!(error_label("PlayPlay license endpoint rate-limited this session; try again in a minute"), "native_license");
        assert_eq!(error_label("Spotify answered 403 for every format"), "native_restricted");
        assert_eq!(error_label("the login has expired"), "signed_out");
        assert_eq!(error_label("Bearer BQsecret failed"), "native_failed");
    }

    #[test]
    fn snapshot_has_the_fields_the_interface_reads() {
        let mut state = PlayerState {
            now_playing: Some(track("spotify:track:a", "Low Sun")),
            context_uri: "spotify:album:b".into(),
            context_label: "Tides".into(),
            shuffle: true,
            repeat: RepeatMode::Context,
            playing: true,
            position_ms: 4_000,
            duration_ms: 200_000,
            ..Default::default()
        };
        state.upcoming = Arc::new(vec![UpcomingItem { source: UpcomingSource::UserQueue(0), track: track("spotify:track:q", "Paper Lanterns") }]);
        let v = state_value_at(Some(&state), 10_000);
        let p = &v["player"];
        assert_eq!(p["song"]["title"], "Low Sun");
        assert_eq!(p["song"]["artist"], "Nova Vale");
        assert_eq!(p["song"]["image"], "https://i.scdn.co/image/spotify:track:a");
        assert_eq!(p["context_uri"], "spotify:album:b");
        assert_eq!(p["context_title"], "Tides");
        assert_eq!(p["playing"], true);
        assert_eq!(p["position_ms"], 4_000);
        assert_eq!(p["as_of_ms"], 10_000);
        assert_eq!(p["repeat_context"], true);
        assert_eq!(p["next"][0]["title"], "Paper Lanterns");
        assert_eq!(p["next"][0]["queued"], true);
        assert_eq!(v["error"], Value::Null);
        assert_eq!(state_value_at(None, 0), Value::Null);
    }
}
