package com.todtnwater.studynote.recording;

import java.time.LocalDateTime;

public record RecordingDetail(
        Long id,
        Long pageId,
        String title,
        String mode,
        String language,
        String status,
        LocalDateTime startedAt,
        LocalDateTime endedAt,
        LocalDateTime maxEndAt,
        long chunkTotal,
        long chunkDone,
        long chunkFailed,
        Integer expectedChunks,
        String transcript,
        String summary,
        String error) {
}
