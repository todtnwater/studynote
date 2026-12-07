package com.todtnwater.studynote.recording;

import java.time.LocalDateTime;

/**
 * 아직 RECORDING 상태인 녹음. 녹음하던 탭이 사라졌을 때 이어서 녹음하거나 끝내기 위한 정보.
 * elapsedMs·remainingMs·sinceLastChunkMs는 서버 시계 기준이라 기기 시계가 틀려도 맞다.
 */
public record ActiveRecording(
        Long id,
        Long pageId,
        String title,
        String mode,
        String language,
        LocalDateTime startedAt,
        LocalDateTime lastChunkAt,
        long elapsedMs,
        long remainingMs,
        Long sinceLastChunkMs,
        long chunkCount,
        int nextSeq,
        int maxSeqExclusive) {
}
