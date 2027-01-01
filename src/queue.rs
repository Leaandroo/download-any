use crate::config::{DownloadConfig, DownloadMode};
use crate::ytdlp::{
    CancelHandle, DetectedPlatform, DownloadEvent, DownloadStage, PlaylistEntry, PlaylistProgress,
    redact_sensitive_text,
};
use std::path::PathBuf;

const MAX_ITEM_LOGS: usize = 250;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QueueItemStatus {
    Queued,
    Downloading,
    Processing,
    Completed,
    Failed,
    Cancelled,
}

impl QueueItemStatus {
    pub fn label(self) -> &'static str {
        match self {
            Self::Queued => "En cola",
            Self::Downloading => "Descargando",
            Self::Processing => "Procesando",
            Self::Completed => "Listo",
            Self::Failed => "Error",
            Self::Cancelled => "Cancelado",
        }
    }

    pub fn is_active(self) -> bool {
        matches!(self, Self::Downloading | Self::Processing)
    }

    pub fn is_in_flight(self) -> bool {
        matches!(self, Self::Queued | Self::Downloading | Self::Processing)
    }

    pub fn is_clearable(self) -> bool {
        matches!(self, Self::Completed | Self::Failed | Self::Cancelled)
    }
}

/// Maps an active `DownloadStage` into either `Downloading` (active transfer)
/// or `Processing` (metadata analysis, FFmpeg remux/convert, or saving).
pub fn classify_active_status(stage: &DownloadStage) -> QueueItemStatus {
    match stage.title.as_str() {
        "Descargando video"
        | "Descargando audio"
        | "Descargando archivo"
        | "Descargando GIF"
        | "Descargando portada"
        | "Descargando subtítulos"
        | "Descargando playlist"
        | "Verificando archivo" => QueueItemStatus::Downloading,
        "Preparando descarga"
        | "Analizando enlace"
        | "Analizando playlist"
        | "Procesando contenido"
        | "Preparando transmisión"
        | "Reintentando descarga"
        | "Uniendo archivos"
        | "Empaquetando video"
        | "Convirtiendo video"
        | "Convirtiendo a GIF"
        | "Convirtiendo audio"
        | "Quitando segmentos"
        | "Incrustando subtítulos"
        | "Incrustando portada"
        | "Guardando metadatos"
        | "Ajustando archivo"
        | "Guardando archivo" => QueueItemStatus::Processing,
        _ if stage.is_determinate => QueueItemStatus::Downloading,
        _ => QueueItemStatus::Processing,
    }
}

pub struct DownloadQueueItem {
    pub id: u64,
    pub run_id: u64,
    pub url: String,
    pub title_hint: Option<String>,
    pub playlist_position: Option<(usize, usize)>,
    pub is_playlist_expansion: bool,
    pub platform: DetectedPlatform,
    pub config: DownloadConfig,
    pub status: QueueItemStatus,
    pub stage: DownloadStage,
    pub playlist_progress: Option<PlaylistProgress>,
    pub progress_percent: f32,
    pub progress_speed: String,
    pub progress_eta: String,
    pub progress_total: String,
    pub saved_files: Vec<PathBuf>,
    pub message: String,
    pub logs: Vec<String>,
    pub show_logs: bool,
    pub logs_copied: bool,
    pub cancel_handle: Option<CancelHandle>,
    pub enqueued_seq: u64,
}

impl DownloadQueueItem {
    pub fn format_tag(&self) -> String {
        match self.config.mode {
            DownloadMode::AudioOnly => self.config.audio_format.label().to_string(),
            DownloadMode::VideoAndAudio | DownloadMode::VideoOnly => format!(
                "{} · {}",
                self.config.quality.label(),
                self.config.video_container.label()
            ),
        }
    }

    pub fn effective_playlist_badge(&self) -> Option<String> {
        if let Some(ref progress) = self.playlist_progress {
            return Some(progress.badge_label());
        }
        self.playlist_position
            .map(|(cur, total)| format!("Playlist · {cur} de {total}"))
    }

    pub fn display_title(&self) -> String {
        if let Some(title) = self
            .playlist_progress
            .as_ref()
            .and_then(|p| p.current_title.as_deref())
            .filter(|t| !t.trim().is_empty())
        {
            return title.to_string();
        }
        if let Some(title) = self.title_hint.as_deref().filter(|t| !t.trim().is_empty()) {
            return title.to_string();
        }
        if self.status == QueueItemStatus::Completed {
            match self.saved_files.len() {
                1 => {
                    if let Some(name) = self.saved_files[0].file_name().and_then(|n| n.to_str()) {
                        return name.to_string();
                    }
                }
                n if n > 1 => {
                    return format!("{n} archivos guardados");
                }
                _ => {}
            }
        }
        self.url.clone()
    }

    pub fn push_log(&mut self, line: String) {
        self.logs.push(redact_sensitive_text(&line));
        self.logs_copied = false;
        if self.logs.len() > MAX_ITEM_LOGS {
            let drain = self.logs.len() - MAX_ITEM_LOGS;
            self.logs.drain(0..drain);
        }
    }
}

#[derive(Debug, Default)]
pub struct QueueEventOutcome {
    pub ignored: bool,
    pub saved_file: Option<PathBuf>,
    pub finished: bool,
    pub finished_with_files: bool,
}

#[derive(Default)]
pub struct DownloadQueue {
    items: Vec<DownloadQueueItem>,
    next_id: u64,
    next_seq: u64,
}

impl DownloadQueue {
    pub fn items(&self) -> &[DownloadQueueItem] {
        &self.items
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn get(&self, id: u64) -> Option<&DownloadQueueItem> {
        self.items.iter().find(|item| item.id == id)
    }

    pub fn get_mut(&mut self, id: u64) -> Option<&mut DownloadQueueItem> {
        self.items.iter_mut().find(|item| item.id == id)
    }

    pub fn active_count(&self) -> usize {
        self.items.iter().filter(|i| i.status.is_active()).count()
    }

    pub fn active_download_count(&self) -> usize {
        self.items
            .iter()
            .filter(|i| i.status.is_active() && !i.is_playlist_expansion)
            .count()
    }

    pub fn queued_count(&self) -> usize {
        self.items
            .iter()
            .filter(|i| i.status == QueueItemStatus::Queued)
            .count()
    }

    pub fn in_flight_count(&self) -> usize {
        self.items.iter().filter(|i| i.status.is_in_flight()).count()
    }

    pub fn clearable_count(&self) -> usize {
        self.items
            .iter()
            .filter(|i| i.status.is_clearable())
            .count()
    }

    pub fn has_active(&self) -> bool {
        self.items.iter().any(|i| i.status.is_active())
    }

    pub fn has_in_flight(&self) -> bool {
        self.items.iter().any(|i| i.status.is_in_flight())
    }

    /// Enqueues a new URL at the tail of the FIFO queue.
    pub fn enqueue(&mut self, url: String, config: DownloadConfig) -> u64 {
        self.enqueue_with_meta(url, config, None, None)
    }

    fn enqueue_with_meta(
        &mut self,
        url: String,
        config: DownloadConfig,
        title_hint: Option<String>,
        playlist_position: Option<(usize, usize)>,
    ) -> u64 {
        self.next_id = self.next_id.wrapping_add(1);
        self.next_seq = self.next_seq.wrapping_add(1);
        let id = self.next_id;
        let trimmed = url.trim().to_string();
        let platform = DetectedPlatform::detect(&trimmed);
        self.items.push(DownloadQueueItem {
            id,
            run_id: 1,
            url: trimmed,
            title_hint,
            playlist_position,
            is_playlist_expansion: false,
            platform,
            config,
            status: QueueItemStatus::Queued,
            stage: DownloadStage::new("En cola", "Esperando turno en la cola...", false),
            playlist_progress: None,
            progress_percent: 0.0,
            progress_speed: String::new(),
            progress_eta: String::new(),
            progress_total: String::new(),
            saved_files: Vec::new(),
            message: String::new(),
            logs: Vec::new(),
            show_logs: false,
            logs_copied: false,
            cancel_handle: None,
            enqueued_seq: self.next_seq,
        });
        id
    }

    /// Inserts an active placeholder item that resolves a playlist into individual parallel items.
    /// Does not consume a download concurrency slot.
    pub fn enqueue_playlist_expansion(
        &mut self,
        url: String,
        config: DownloadConfig,
    ) -> (u64, u64) {
        self.next_id = self.next_id.wrapping_add(1);
        self.next_seq = self.next_seq.wrapping_add(1);
        let id = self.next_id;
        let trimmed = url.trim().to_string();
        let platform = DetectedPlatform::detect(&trimmed);
        self.items.push(DownloadQueueItem {
            id,
            run_id: 1,
            url: trimmed,
            title_hint: None,
            playlist_position: None,
            is_playlist_expansion: true,
            platform,
            config,
            status: QueueItemStatus::Processing,
            stage: DownloadStage::new(
                "Analizando playlist",
                "Obteniendo lista de elementos...",
                false,
            ),
            playlist_progress: None,
            progress_percent: 0.0,
            progress_speed: String::new(),
            progress_eta: String::new(),
            progress_total: String::new(),
            saved_files: Vec::new(),
            message: String::new(),
            logs: Vec::new(),
            show_logs: false,
            logs_copied: false,
            cancel_handle: None,
            enqueued_seq: self.next_seq,
        });
        (id, 1)
    }

    pub fn update_playlist_expansion_progress(
        &mut self,
        id: u64,
        run_id: u64,
        found: usize,
        playlist_title: Option<String>,
    ) -> bool {
        let Some(item) = self.get_mut(id) else {
            return false;
        };
        if item.run_id != run_id || !item.is_playlist_expansion || !item.status.is_active() {
            return false;
        }
        if item.title_hint.is_none() && playlist_title.is_some() {
            item.title_hint = playlist_title;
        }
        let detail = if found == 1 {
            "1 elemento encontrado...".to_string()
        } else {
            format!("{found} elementos encontrados...")
        };
        item.stage = DownloadStage::new("Analizando playlist", detail, false);
        true
    }

    pub fn push_item_log(&mut self, id: u64, run_id: u64, line: String) -> bool {
        let Some(item) = self.get_mut(id) else {
            return false;
        };
        if item.run_id != run_id || !item.status.is_active() {
            return false;
        }
        item.push_log(line);
        true
    }

    /// Replaces a playlist-expansion placeholder in-place with individual queued items
    /// (all with `no_playlist = true`) so they run in parallel across concurrency slots.
    pub fn replace_playlist_expansion(
        &mut self,
        placeholder_id: u64,
        run_id: u64,
        entries: Vec<PlaylistEntry>,
    ) -> Vec<u64> {
        let Some(pos) = self.items.iter().position(|i| i.id == placeholder_id) else {
            return Vec::new();
        };
        if self.items[pos].run_id != run_id
            || !self.items[pos].is_playlist_expansion
            || !self.items[pos].status.is_active()
        {
            return Vec::new();
        }
        if entries.is_empty() {
            return Vec::new();
        }

        let placeholder = self.items.remove(pos);
        let mut item_config = placeholder.config;
        item_config.no_playlist = true;

        let total = entries.len();
        let mut new_items = Vec::with_capacity(total);
        let mut new_ids = Vec::with_capacity(total);

        for (idx, entry) in entries.into_iter().enumerate() {
            self.next_id = self.next_id.wrapping_add(1);
            self.next_seq = self.next_seq.wrapping_add(1);
            let id = self.next_id;
            let platform = DetectedPlatform::detect(&entry.url);
            new_ids.push(id);
            new_items.push(DownloadQueueItem {
                id,
                run_id: 1,
                url: entry.url,
                title_hint: entry.title,
                playlist_position: (total > 1).then_some((idx + 1, total)),
                is_playlist_expansion: false,
                platform,
                config: item_config.clone(),
                status: QueueItemStatus::Queued,
                stage: DownloadStage::new("En cola", "Esperando turno en la cola...", false),
                playlist_progress: None,
                progress_percent: 0.0,
                progress_speed: String::new(),
                progress_eta: String::new(),
                progress_total: String::new(),
                saved_files: Vec::new(),
                message: String::new(),
                logs: Vec::new(),
                show_logs: false,
                logs_copied: false,
                cancel_handle: None,
                enqueued_seq: self.next_seq,
            });
        }

        self.items.splice(pos..pos, new_items);
        new_ids
    }

    pub fn fail_playlist_expansion(
        &mut self,
        placeholder_id: u64,
        run_id: u64,
        message: String,
    ) -> bool {
        let Some(item) = self.get_mut(placeholder_id) else {
            return false;
        };
        if item.run_id != run_id || !item.is_playlist_expansion || !item.status.is_active() {
            return false;
        }
        item.cancel_handle = None;
        item.status = QueueItemStatus::Failed;
        item.message = message;
        true
    }

    /// Transitions a failed/cancelled playlist-expansion item back into active probing.
    pub fn restart_playlist_expansion(&mut self, id: u64) -> Option<(u64, String, DownloadConfig)> {
        let item = self.get_mut(id)?;
        if !item.is_playlist_expansion
            || !matches!(
                item.status,
                QueueItemStatus::Failed | QueueItemStatus::Cancelled
            )
        {
            return None;
        }
        item.run_id = item.run_id.wrapping_add(1);
        item.status = QueueItemStatus::Processing;
        item.stage = DownloadStage::new(
            "Analizando playlist",
            "Obteniendo lista de elementos...",
            false,
        );
        item.message.clear();
        item.logs.clear();
        item.show_logs = false;
        item.logs_copied = false;
        item.cancel_handle = None;
        Some((item.run_id, item.url.clone(), item.config.clone()))
    }

    /// Returns the IDs of queued items to start right now in strict FIFO order
    /// without exceeding `max_concurrent` active downloads.
    pub fn next_ids_to_start(&self, max_concurrent: usize) -> Vec<u64> {
        let limit = max_concurrent.max(1);
        let active = self.active_download_count();
        if active >= limit {
            return Vec::new();
        }
        let available_slots = limit - active;
        let mut queued: Vec<(u64, u64)> = self
            .items
            .iter()
            .filter(|i| i.status == QueueItemStatus::Queued && !i.is_playlist_expansion)
            .map(|i| (i.enqueued_seq, i.id))
            .collect();
        queued.sort_by_key(|(seq, _)| *seq);
        queued
            .into_iter()
            .take(available_slots)
            .map(|(_, id)| id)
            .collect()
    }

    /// Transitions a queued item into active execution and returns its launch snapshot.
    pub fn begin_item(&mut self, id: u64) -> Option<(u64, String, DownloadConfig)> {
        let item = self.get_mut(id)?;
        if item.status != QueueItemStatus::Queued {
            return None;
        }
        item.status = QueueItemStatus::Processing;
        item.stage = DownloadStage::preparing();
        item.playlist_progress = None;
        item.progress_percent = 0.0;
        item.progress_speed.clear();
        item.progress_eta.clear();
        item.progress_total.clear();
        item.saved_files.clear();
        item.message.clear();
        item.logs.clear();
        item.show_logs = false;
        item.logs_copied = false;
        Some((item.run_id, item.url.clone(), item.config.clone()))
    }

    pub fn attach_cancel_handle(&mut self, id: u64, run_id: u64, handle: CancelHandle) -> bool {
        if let Some(item) = self.get_mut(id)
            && item.run_id == run_id
            && item.status.is_active()
        {
            item.cancel_handle = Some(handle);
            true
        } else {
            handle.cancel();
            false
        }
    }

    /// Applies a streamed `DownloadEvent` to the matching `(id, run_id)` item.
    /// Events from stale/cancelled runs are safely ignored.
    pub fn apply_event(
        &mut self,
        id: u64,
        run_id: u64,
        event: DownloadEvent,
    ) -> QueueEventOutcome {
        let Some(item) = self.get_mut(id) else {
            return QueueEventOutcome {
                ignored: true,
                ..Default::default()
            };
        };
        if item.run_id != run_id || !item.status.is_active() {
            return QueueEventOutcome {
                ignored: true,
                ..Default::default()
            };
        }

        let mut outcome = QueueEventOutcome::default();
        match event {
            DownloadEvent::Started { command_preview } => {
                item.push_log(format!("$ {command_preview}"));
            }
            DownloadEvent::Stage(stage) => {
                let should_reset_progress = item.stage != stage || stage.is_determinate;
                item.status = classify_active_status(&stage);
                item.stage = stage;
                if should_reset_progress {
                    item.progress_percent = 0.0;
                    item.progress_speed.clear();
                    item.progress_eta.clear();
                    item.progress_total.clear();
                }
            }
            DownloadEvent::PlaylistProgress { current, total } => {
                item.playlist_progress = Some(PlaylistProgress::new(current, total));
            }
            DownloadEvent::PlaylistItemTitle(title) => {
                if let Some(playlist) = item.playlist_progress.as_mut() {
                    playlist.current_title = Some(title);
                }
            }
            DownloadEvent::Progress {
                percent,
                speed,
                eta,
                total,
            } => {
                if !item.stage.is_determinate
                    && matches!(
                        item.stage.title.as_str(),
                        "Preparando descarga"
                            | "Analizando enlace"
                            | "Procesando contenido"
                            | "Descargando playlist"
                    )
                {
                    item.stage = DownloadStage::new("Descargando archivo", "Descargando...", true);
                }
                item.status = QueueItemStatus::Downloading;
                item.progress_percent = percent.clamp(0.0, 100.0);
                item.progress_speed = speed;
                item.progress_eta = eta;
                item.progress_total = total;
            }
            DownloadEvent::Log(line) => {
                item.push_log(line);
            }
            DownloadEvent::FileSaved(path) => {
                outcome.saved_file = Some(path.clone());
                item.saved_files.push(path);
            }
            DownloadEvent::Finished { success, message } => {
                item.cancel_handle = None;
                outcome.finished = true;
                if success {
                    item.progress_percent = 100.0;
                    item.status = QueueItemStatus::Completed;
                    item.message = message;
                    outcome.finished_with_files = !item.saved_files.is_empty();
                } else {
                    item.status = QueueItemStatus::Failed;
                    item.message = message;
                }
            }
        }
        outcome
    }

    pub fn mark_disconnected(&mut self, id: u64, run_id: u64) -> bool {
        let Some(item) = self.get_mut(id) else {
            return false;
        };
        if item.run_id != run_id || !item.status.is_active() {
            return false;
        }
        item.cancel_handle = None;
        item.status = QueueItemStatus::Failed;
        item.message = "La descarga se interrumpió inesperadamente.".to_string();
        true
    }

    /// Cancels a single queued or active item without touching any sibling items.
    /// Returns the `CancelHandle` (if active) so the caller can terminate the child process.
    pub fn cancel_item(&mut self, id: u64) -> Option<CancelHandle> {
        let item = self.get_mut(id)?;
        if !item.status.is_in_flight() {
            return None;
        }
        item.run_id = item.run_id.wrapping_add(1);
        let handle = item.cancel_handle.take();
        item.status = QueueItemStatus::Cancelled;
        item.stage = DownloadStage::new("Cancelado", "Descarga cancelada.", false);
        item.progress_percent = 0.0;
        item.progress_speed.clear();
        item.progress_eta.clear();
        item.progress_total.clear();
        item.message = "Descarga cancelada.".to_string();
        handle
    }

    /// Re-queues a failed or cancelled item at the tail of the FIFO queue.
    pub fn retry_item(&mut self, id: u64) -> bool {
        let Some(pos) = self.items.iter().position(|item| item.id == id) else {
            return false;
        };
        if !matches!(
            self.items[pos].status,
            QueueItemStatus::Failed | QueueItemStatus::Cancelled
        ) {
            return false;
        }
        self.next_seq = self.next_seq.wrapping_add(1);
        let next_seq = self.next_seq;
        let item = &mut self.items[pos];
        item.run_id = item.run_id.wrapping_add(1);
        item.enqueued_seq = next_seq;
        item.status = QueueItemStatus::Queued;
        item.stage = DownloadStage::new("En cola", "Esperando turno en la cola...", false);
        item.playlist_progress = None;
        item.progress_percent = 0.0;
        item.progress_speed.clear();
        item.progress_eta.clear();
        item.progress_total.clear();
        item.saved_files.clear();
        item.message.clear();
        item.logs.clear();
        item.show_logs = false;
        item.logs_copied = false;
        item.cancel_handle = None;
        true
    }

    /// Removes a single item from the queue. If it was active, returns its `CancelHandle`.
    pub fn remove_item(&mut self, id: u64) -> Option<CancelHandle> {
        let pos = self.items.iter().position(|i| i.id == id)?;
        let mut removed = self.items.remove(pos);
        removed.cancel_handle.take()
    }

    /// Removes all completed, failed, and cancelled items while keeping queued and active items.
    pub fn clear_finished(&mut self) -> usize {
        let before = self.items.len();
        self.items.retain(|i| !i.status.is_clearable());
        before - self.items.len()
    }

    /// Cancels every active/queued item and returns all active `CancelHandle`s (used on app exit).
    pub fn cancel_all(&mut self) -> Vec<CancelHandle> {
        let mut handles = Vec::new();
        for item in &mut self.items {
            if item.status.is_in_flight() {
                item.run_id = item.run_id.wrapping_add(1);
                if let Some(h) = item.cancel_handle.take() {
                    handles.push(h);
                }
                item.status = QueueItemStatus::Cancelled;
                item.message = "Descarga cancelada.".to_string();
            }
        }
        handles
    }

    pub fn toggle_item_logs(&mut self, id: u64) -> bool {
        let Some(item) = self.get_mut(id) else {
            return false;
        };
        item.show_logs = !item.show_logs;
        true
    }

    /// Collects recent redacted logs across queue items (newest items last) for diagnostics.
    pub fn recent_logs(&self, max_lines: usize) -> Vec<String> {
        let mut all = Vec::new();
        for item in &self.items {
            for line in &item.logs {
                all.push(line.clone());
            }
        }
        if all.len() > max_lines {
            all.drain(0..(all.len() - max_lines));
        }
        all
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_config() -> DownloadConfig {
        DownloadConfig::default()
    }

    #[test]
    fn fifo_scheduling_respects_concurrency_limit() {
        let mut q = DownloadQueue::default();
        let id1 = q.enqueue("https://youtu.be/aaa".to_string(), test_config());
        let id2 = q.enqueue("https://youtu.be/bbb".to_string(), test_config());
        let id3 = q.enqueue("https://youtu.be/ccc".to_string(), test_config());

        // With concurrency = 2, only first two items start in FIFO order
        assert_eq!(q.next_ids_to_start(2), vec![id1, id2]);
        assert!(q.begin_item(id1).is_some());
        assert!(q.begin_item(id2).is_some());
        assert_eq!(q.active_count(), 2);
        assert_eq!(q.queued_count(), 1);
        assert!(q.next_ids_to_start(2).is_empty());

        // Raising concurrency to 3 immediately promotes id3
        assert_eq!(q.next_ids_to_start(3), vec![id3]);

        // Completing id1 frees a slot for id3 under concurrency = 2
        let run1 = q.get(id1).unwrap().run_id;
        let out = q.apply_event(
            id1,
            run1,
            DownloadEvent::Finished {
                success: true,
                message: "OK".to_string(),
            },
        );
        assert!(out.finished);
        assert_eq!(q.get(id1).unwrap().status, QueueItemStatus::Completed);
        assert_eq!(q.next_ids_to_start(2), vec![id3]);
    }

    #[test]
    fn cancelling_or_failing_one_item_is_isolated_from_siblings() {
        let mut q = DownloadQueue::default();
        let id1 = q.enqueue("https://youtu.be/one".to_string(), test_config());
        let id2 = q.enqueue("https://youtu.be/two".to_string(), test_config());
        let id3 = q.enqueue("https://youtu.be/three".to_string(), test_config());

        let (run1, _, _) = q.begin_item(id1).unwrap();
        let (run2, _, _) = q.begin_item(id2).unwrap();
        let h1 = CancelHandle::new();
        let h2 = CancelHandle::new();
        assert!(q.attach_cancel_handle(id1, run1, h1));
        assert!(q.attach_cancel_handle(id2, run2, h2));

        // Cancel item 1 only
        let cancelled_handle = q.cancel_item(id1);
        assert!(cancelled_handle.is_some());
        cancelled_handle.unwrap().cancel();
        assert_eq!(q.get(id1).unwrap().status, QueueItemStatus::Cancelled);

        // Item 2 must remain completely untouched and active
        assert!(q.get(id2).unwrap().status.is_active());
        assert!(q.get(id2).unwrap().cancel_handle.is_some());

        // Stale event for item 1's old run_id must be ignored
        let stale = q.apply_event(
            id1,
            run1,
            DownloadEvent::Progress {
                percent: 80.0,
                speed: "2MiB/s".to_string(),
                eta: "00:05".to_string(),
                total: "10MiB".to_string(),
            },
        );
        assert!(stale.ignored);
        assert_eq!(q.get(id1).unwrap().status, QueueItemStatus::Cancelled);

        // Item 3 can now start in the freed slot
        assert_eq!(q.next_ids_to_start(2), vec![id3]);

        // Failing item 2 does not affect item 3
        let (run3, _, _) = q.begin_item(id3).unwrap();
        q.apply_event(
            id2,
            run2,
            DownloadEvent::Finished {
                success: false,
                message: "Error de red".to_string(),
            },
        );
        assert_eq!(q.get(id2).unwrap().status, QueueItemStatus::Failed);
        assert!(q.get(id3).unwrap().status.is_active());

        // Item 3 finishes cleanly
        q.apply_event(
            id3,
            run3,
            DownloadEvent::FileSaved(PathBuf::from("/tmp/video.mp4")),
        );
        let done = q.apply_event(
            id3,
            run3,
            DownloadEvent::Finished {
                success: true,
                message: "Listo".to_string(),
            },
        );
        assert!(done.finished_with_files);
        assert_eq!(q.get(id3).unwrap().status, QueueItemStatus::Completed);
    }

    #[test]
    fn retry_requeues_failed_or_cancelled_at_fifo_tail() {
        let mut q = DownloadQueue::default();
        let id1 = q.enqueue("https://youtu.be/first".to_string(), test_config());
        let id2 = q.enqueue("https://youtu.be/second".to_string(), test_config());

        let (run1, _, _) = q.begin_item(id1).unwrap();
        q.apply_event(
            id1,
            run1,
            DownloadEvent::Finished {
                success: false,
                message: "Falló".to_string(),
            },
        );
        assert_eq!(q.get(id1).unwrap().status, QueueItemStatus::Failed);

        // Retry id1 -> goes behind already-queued id2 in FIFO order
        assert!(q.retry_item(id1));
        assert_eq!(q.get(id1).unwrap().status, QueueItemStatus::Queued);
        assert_ne!(q.get(id1).unwrap().run_id, run1);
        assert_eq!(q.next_ids_to_start(1), vec![id2]);
    }

    #[test]
    fn clear_finished_keeps_queued_and_active_items() {
        let mut q = DownloadQueue::default();
        let id_active = q.enqueue("https://youtu.be/active".to_string(), test_config());
        let id_done = q.enqueue("https://youtu.be/done".to_string(), test_config());
        let id_err = q.enqueue("https://youtu.be/err".to_string(), test_config());
        let id_cancel = q.enqueue("https://youtu.be/cancel".to_string(), test_config());
        let id_queued = q.enqueue("https://youtu.be/queued".to_string(), test_config());

        q.begin_item(id_active).unwrap();
        let (run_done, _, _) = q.begin_item(id_done).unwrap();
        q.apply_event(
            id_done,
            run_done,
            DownloadEvent::Finished {
                success: true,
                message: "OK".to_string(),
            },
        );
        let (run_err, _, _) = q.begin_item(id_err).unwrap();
        q.apply_event(
            id_err,
            run_err,
            DownloadEvent::Finished {
                success: false,
                message: "Boom".to_string(),
            },
        );
        q.cancel_item(id_cancel);

        assert_eq!(q.clearable_count(), 3);
        let cleared = q.clear_finished();
        assert_eq!(cleared, 3);
        let remaining_ids: Vec<u64> = q.items().iter().map(|i| i.id).collect();
        assert_eq!(remaining_ids, vec![id_active, id_queued]);
    }

    #[test]
    fn active_stage_classification_distinguishes_downloading_and_processing() {
        assert_eq!(
            classify_active_status(&DownloadStage::new("Descargando video", "...", true)),
            QueueItemStatus::Downloading
        );
        assert_eq!(
            classify_active_status(&DownloadStage::new("Descargando GIF", "...", false)),
            QueueItemStatus::Downloading
        );
        assert_eq!(
            classify_active_status(&DownloadStage::new("Analizando enlace", "...", false)),
            QueueItemStatus::Processing
        );
        assert_eq!(
            classify_active_status(&DownloadStage::new("Uniendo archivos", "...", false)),
            QueueItemStatus::Processing
        );
        assert_eq!(
            classify_active_status(&DownloadStage::new("Guardando archivo", "...", false)),
            QueueItemStatus::Processing
        );
    }

    #[test]
    fn playlist_expansion_replaces_placeholder_and_schedules_items_in_parallel() {
        let mut q = DownloadQueue::default();
        let mut cfg = test_config();
        cfg.no_playlist = false;

        let (placeholder_id, run_id) = q.enqueue_playlist_expansion(
            "https://music.youtube.com/playlist?list=PL123".to_string(),
            cfg,
        );
        assert!(q.get(placeholder_id).unwrap().is_playlist_expansion);
        // Placeholder does not block download concurrency slots
        assert_eq!(q.active_download_count(), 0);
        assert_eq!(q.active_count(), 1);

        assert!(q.update_playlist_expansion_progress(
            placeholder_id,
            run_id,
            3,
            Some("Mi Playlist".to_string()),
        ));
        assert_eq!(
            q.get(placeholder_id).unwrap().display_title(),
            "Mi Playlist"
        );

        let entries = vec![
            PlaylistEntry {
                url: "https://music.youtube.com/watch?v=aaa".to_string(),
                title: Some("Tema 1".to_string()),
            },
            PlaylistEntry {
                url: "https://music.youtube.com/watch?v=bbb".to_string(),
                title: Some("Tema 2".to_string()),
            },
            PlaylistEntry {
                url: "https://music.youtube.com/watch?v=ccc".to_string(),
                title: Some("Tema 3".to_string()),
            },
        ];
        let ids = q.replace_playlist_expansion(placeholder_id, run_id, entries);
        assert_eq!(ids.len(), 3);
        assert!(q.get(placeholder_id).is_none());

        // Each expanded item enforces no_playlist=true and keeps its title & badge
        let first = q.get(ids[0]).unwrap();
        assert!(first.config.no_playlist);
        assert_eq!(first.display_title(), "Tema 1");
        assert_eq!(
            first.effective_playlist_badge().as_deref(),
            Some("Playlist · 1 de 3")
        );

        // Concurrency=2 launches the first 2 playlist tracks in parallel right away
        assert_eq!(q.next_ids_to_start(2), vec![ids[0], ids[1]]);
    }
}
