//! Offline playlists for the native Android player.
//!
//! A download saves the playlist metadata with [`OfflineManifest`] and pins
//! every playable track in [`AudioCache`]. The player and the library fall back
//! to that snapshot when Spotify cannot be reached.

use mystify_core::catalog::{self, LibraryV3, PlaylistPage, Track, COLLECTION_TRACKS_URI, LIKED_SONGS_URI};
use mystify_core::downloads::{self, DownloadError, OfflineManifest, OfflinePlaylist};
use mystify_core::{ApiClient, AudioCache, SpClient, SpotifyError};
use serde::Serialize;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

#[derive(Clone, Debug, Default, Serialize)]
pub struct OfflinePlaylistInfo {
    pub uri: String,
    pub title: String,
    pub owner: String,
    pub track_count: usize,
    pub total_ms: u64,
}

#[derive(Clone, Debug, Serialize)]
pub struct ActiveDownload {
    pub uri: String,
    pub title: String,
    pub done: usize,
    pub total: usize,
    pub canceling: bool,
    #[serde(skip)]
    cancel: Arc<AtomicBool>,
}

#[derive(Clone, Debug, Serialize)]
pub struct DownloadEvent {
    pub serial: u64,
    pub uri: String,
    pub title: String,
    pub ok: bool,
    pub error: Option<&'static str>,
}

/// What the interface sees of the downloads.
#[derive(Clone, Debug, Default, Serialize)]
pub struct DownloadsView {
    pub playlists: Vec<OfflinePlaylistInfo>,
    pub active: Option<ActiveDownload>,
    pub last: Option<DownloadEvent>,
}

#[derive(Default)]
pub struct DownloadState {
    active: Option<ActiveDownload>,
    last: Option<DownloadEvent>,
    serial: u64,
    cleaned: bool,
}

impl DownloadState {
    pub fn begin(&mut self, uri: &str, title: &str) -> Result<Arc<AtomicBool>, &'static str> {
        if self.active.is_some() {
            return Err("download_busy");
        }
        let cancel = Arc::new(AtomicBool::new(false));
        self.active = Some(ActiveDownload {
            uri: uri.to_string(),
            title: title.to_string(),
            done: 0,
            total: 0,
            canceling: false,
            cancel: cancel.clone(),
        });
        Ok(cancel)
    }

    pub fn is_busy(&self) -> bool {
        self.active.is_some()
    }

    pub fn cancel(&mut self) {
        if let Some(active) = self.active.as_mut() {
            active.canceling = true;
            active.cancel.store(true, Ordering::Relaxed);
        }
    }

    pub fn metadata(&mut self, uri: &str, title: &str, total: usize) {
        if let Some(active) = self.active.as_mut().filter(|a| a.uri == uri) {
            if !title.is_empty() {
                active.title = title.to_string();
            }
            active.total = total;
        }
    }

    pub fn advance(&mut self, uri: &str, done: usize, total: usize) {
        if let Some(active) = self.active.as_mut().filter(|a| a.uri == uri) {
            active.done = done;
            active.total = total;
        }
    }

    pub fn finish(&mut self, uri: &str, result: Result<(), &'static str>) {
        let title = if self.active.as_ref().is_some_and(|a| a.uri == uri) {
            self.active.take().map(|a| a.title).unwrap_or_default()
        } else {
            String::new()
        };
        self.serial += 1;
        self.last = Some(DownloadEvent {
            serial: self.serial,
            uri: uri.to_string(),
            title,
            ok: result.is_ok(),
            error: result.err(),
        });
    }

    pub fn view(&mut self) -> DownloadsView {
        let cache = AudioCache::default_dir();
        let mut manifest = OfflineManifest::load_default();
        if !manifest.playlists.is_empty() && manifest.prune_missing(&cache) {
            let _ = manifest.save_default();
        }
        // Leftovers from a download interrupted by the system. Only safe while
        // nothing is downloading, because those pins are not in the manifest yet.
        if !self.cleaned && self.active.is_none() {
            self.cleaned = true;
            OfflineManifest::cleanup_unsaved(&OfflineManifest::default_path(), &cache);
        }
        let mut playlists: Vec<OfflinePlaylistInfo> = manifest
            .playlists
            .values()
            .map(|p| OfflinePlaylistInfo {
                uri: p.uri.clone(),
                title: p.title.clone(),
                owner: p.owner.clone(),
                track_count: p.tracks.len(),
                total_ms: p.total_ms,
            })
            .collect();
        playlists.sort_by_key(|p| (p.title.to_lowercase(), p.uri.clone()));
        DownloadsView {
            playlists,
            active: self.active.clone(),
            last: self.last.clone(),
        }
    }
}

/// Whether an online error should fall back to downloaded metadata. A revoked
/// login has to be shown as signed out instead of quietly playing offline.
pub fn can_fall_back(error: &SpotifyError) -> bool {
    !matches!(
        error,
        SpotifyError::MissingToken | SpotifyError::Status { status: 401, .. }
    )
}

pub fn saved_library() -> Option<LibraryV3> {
    let manifest = OfflineManifest::load_default();
    (!manifest.is_empty()).then(|| manifest.library())
}

pub fn saved_playlist(uri: &str) -> Option<PlaylistPage> {
    OfflineManifest::load_default()
        .get(uri)
        .map(OfflinePlaylist::to_page)
}

pub fn saved_context(context: &str) -> Option<(String, Vec<Track>)> {
    let manifest = OfflineManifest::load_default();
    let playlist = manifest.get(context)?;
    let title = if playlist.title.is_empty() {
        "Offline".to_string()
    } else {
        playlist.title.clone()
    };
    Some((title, playlist.tracks.clone()))
}

pub fn saved_track(uri: &str) -> Option<Track> {
    OfflineManifest::load_default().track(uri).cloned()
}

pub fn saved_tracks() -> HashMap<String, Track> {
    OfflineManifest::load_default()
        .playlists
        .values()
        .flat_map(|p| p.tracks.iter())
        .filter(|t| t.uri.starts_with("spotify:track:"))
        .fold(HashMap::new(), |mut out, track| {
            out.entry(track.uri.clone()).or_insert_with(|| track.clone());
            out
        })
}

pub async fn load_playlist(
    api: &ApiClient,
    sp: &SpClient,
    uri: &str,
    viewer: Option<&str>,
) -> Result<PlaylistPage, SpotifyError> {
    let key = downloads::canonical_uri(uri);
    if key == COLLECTION_TRACKS_URI || key == LIKED_SONGS_URI {
        catalog::load_liked_songs_for(sp, api, viewer).await
    } else {
        catalog::load_playlist_for(sp, api, &key, viewer).await
    }
}

pub fn download_error(error: &SpotifyError) -> &'static str {
    match error {
        SpotifyError::MissingToken | SpotifyError::Status { status: 401, .. } => "signed_out",
        SpotifyError::Status { status: 403, .. } => "download_restricted",
        SpotifyError::Status { status: 429, .. } => "rate_limited",
        SpotifyError::Http(_) => "offline",
        _ => "download_failed",
    }
}

/// Downloads the playlist in the background and records it in the manifest.
/// Caller must have called [`DownloadState::begin`] with the same `uri`.
pub async fn run_download(
    api: ApiClient,
    sp: SpClient,
    uri: String,
    viewer: Option<String>,
    cancel: Arc<AtomicBool>,
    state: Arc<Mutex<DownloadState>>,
) {
    let cache = AudioCache::default_dir();
    let result = download_and_save(&api, &sp, &uri, viewer.as_deref(), &cancel, &cache, &state).await;
    if let Ok(mut downloads) = state.lock() {
        downloads.finish(&uri, result);
    }
}

async fn download_and_save(
    api: &ApiClient,
    sp: &SpClient,
    uri: &str,
    viewer: Option<&str>,
    cancel: &AtomicBool,
    cache: &AudioCache,
    state: &Arc<Mutex<DownloadState>>,
) -> Result<(), &'static str> {
    let page = load_playlist(api, sp, uri, viewer)
        .await
        .map_err(|e| download_error(&e))?;
    let playlist = OfflinePlaylist::from(&page);
    let total = playlist.download_uris().len();
    if let Ok(mut downloads) = state.lock() {
        downloads.metadata(uri, &playlist.title, total);
    }
    let result = downloads::download_playlist(sp, cache, &playlist, cancel, |done, total| {
        if let Ok(mut downloads) = state.lock() {
            downloads.advance(uri, done, total);
        }
    })
    .await;
    match result {
        Ok(()) => {
            let mut manifest = OfflineManifest::load_default();
            manifest.insert(playlist);
            match manifest.save_default() {
                Ok(()) => Ok(()),
                Err(_) => {
                    OfflineManifest::cleanup_unsaved(&OfflineManifest::default_path(), cache);
                    Err("download_storage")
                }
            }
        }
        Err(DownloadError::Cancelled) => {
            OfflineManifest::cleanup_unsaved(&OfflineManifest::default_path(), cache);
            Err("cancelled")
        }
        Err(DownloadError::Empty) => {
            OfflineManifest::cleanup_unsaved(&OfflineManifest::default_path(), cache);
            Err("download_empty")
        }
        Err(DownloadError::Spotify(e)) => {
            OfflineManifest::cleanup_unsaved(&OfflineManifest::default_path(), cache);
            Err(download_error(&e))
        }
    }
}

/// A representative response for the shared Rust/Kotlin shape test.
#[cfg(test)]
pub fn sample_view() -> DownloadsView {
    DownloadsView {
        playlists: vec![OfflinePlaylistInfo {
            uri: "spotify:playlist:p".into(),
            title: "Mornings".into(),
            owner: "You".into(),
            track_count: 1,
            total_ms: 200_000,
        }],
        active: Some(ActiveDownload {
            uri: "spotify:playlist:p".into(),
            title: "Mornings".into(),
            done: 1,
            total: 2,
            canceling: false,
            cancel: Arc::new(AtomicBool::new(false)),
        }),
        last: Some(DownloadEvent {
            serial: 1,
            uri: "spotify:playlist:p".into(),
            title: "Mornings".into(),
            ok: true,
            error: None,
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn download_progress_cancels_and_finishes() {
        let mut state = DownloadState::default();
        let cancel = state.begin("spotify:playlist:p", "Road").unwrap();
        assert_eq!(
            state.begin("spotify:playlist:q", "Other").unwrap_err(),
            "download_busy"
        );
        state.metadata("spotify:playlist:p", "Road Trip", 2);
        state.metadata("spotify:playlist:q", "Ignored", 9);
        assert_eq!(state.active.as_ref().unwrap().title, "Road Trip");
        assert_eq!(state.active.as_ref().unwrap().total, 2);
        state.advance("spotify:playlist:p", 1, 2);
        assert_eq!(state.active.as_ref().unwrap().done, 1);
        state.cancel();
        assert!(state.active.as_ref().unwrap().canceling);
        assert!(cancel.load(Ordering::Relaxed));
        state.finish("spotify:playlist:p", Err("cancelled"));
        assert!(state.active.is_none());
        let last = state.last.as_ref().unwrap();
        assert_eq!(last.title, "Road Trip");
        assert_eq!(last.error, Some("cancelled"));
        assert!(!last.ok);
        assert_eq!(last.serial, 1);

        let cancel = state.begin("spotify:playlist:q", "Other").unwrap();
        assert!(!cancel.load(Ordering::Relaxed));
        state.finish("spotify:playlist:q", Ok(()));
        let last = state.last.as_ref().unwrap();
        assert!(last.ok);
        assert_eq!(last.error, None);
        assert_eq!(last.serial, 2);
    }

    #[test]
    fn saved_manifest_drives_offline_pages_tracks_and_library() {
        use mystify_core::catalog::{ArtistRef, Track};
        let dir = std::env::temp_dir().join(format!(
            "mystify-mobile-offline-{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        mystify_core::user_data::set_data_home(dir.clone());
        let track = Track {
            uri: "spotify:track:a".into(),
            title: "Low Sun".into(),
            artist_names: "Nova Vale".into(),
            artists: vec![ArtistRef {
                uri: "spotify:artist:a".into(),
                name: "Nova Vale".into(),
            }],
            duration_ms: 123_000,
            playable: true,
            ..Default::default()
        };
        let cache = AudioCache::default_dir();
        cache.put_pinned(&track.uri, 2, &vec![1u8; 128]).unwrap();
        let mut manifest = OfflineManifest::default();
        manifest.insert(OfflinePlaylist {
            uri: "spotify:playlist:p".into(),
            title: "Road".into(),
            owner: "You".into(),
            tracks: vec![track],
            total_tracks: 1,
            total_ms: 123_000,
            ..Default::default()
        });
        manifest.save_default().unwrap();

        let library = saved_library().expect("offline library");
        assert_eq!(library.items.len(), 1);
        assert_eq!(library.items[0].name, "Road");
        let page = saved_playlist("spotify:playlist:p").unwrap();
        assert_eq!(page.title, "Road");
        assert_eq!(page.tracks.len(), 1);
        let (title, tracks) = saved_context("spotify:playlist:p").unwrap();
        assert_eq!((title.as_str(), tracks.len()), ("Road", 1));
        assert_eq!(saved_track("spotify:track:a").unwrap().title, "Low Sun");

        let mut state = DownloadState::default();
        let view = state.view();
        assert_eq!(view.playlists.len(), 1);
        assert_eq!(view.playlists[0].track_count, 1);

        AudioCache::default_dir().remove_pin("spotify:track:a");
        let view = state.view();
        assert!(view.playlists.is_empty());
        assert!(saved_playlist("spotify:playlist:p").is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn revoked_logins_do_not_fall_back_to_downloads() {
        assert!(!can_fall_back(&SpotifyError::MissingToken));
        assert!(!can_fall_back(&SpotifyError::Status {
            status: 401,
            body: String::new()
        }));
        assert!(can_fall_back(&SpotifyError::Status {
            status: 429,
            body: String::new()
        }));
        assert_eq!(
            download_error(&SpotifyError::Status {
                status: 403,
                body: String::new()
            }),
            "download_restricted"
        );
        assert_eq!(
            download_error(&SpotifyError::Status {
                status: 429,
                body: String::new()
            }),
            "rate_limited"
        );
    }
}
