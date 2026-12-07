package com.todtnwater.studynote.recording;

import java.time.LocalDateTime;

public record RecordingSummary(
        Long id,
        Long pageId,
        String title,
        String mode,
        String status,
        LocalDateTime startedAt,
        LocalDateTime endedAt,
        long chunkTotal,
        long chunkDone) {
}
