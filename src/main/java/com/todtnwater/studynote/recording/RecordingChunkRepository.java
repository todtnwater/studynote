package com.todtnwater.studynote.recording;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RecordingChunkRepository extends JpaRepository<RecordingChunk, Long> {

    Optional<RecordingChunk> findByRecordingIdAndSeq(Long recordingId, int seq);

    List<RecordingChunk> findByRecordingIdOrderBySeqAsc(Long recordingId);

    long countByRecordingId(Long recordingId);

    long countByRecordingIdAndStatus(Long recordingId, String status);

    /** 이 사용자의 녹음에 since 이후 올라온 조각 수 (하루 녹음 한도 계산용) */
    @Query(value = "SELECT COUNT(*) FROM recording_chunk c JOIN recording r ON r.id = c.recording_id "
            + "WHERE r.user_id = :userId AND c.created_at >= :since", nativeQuery = true)
    long countUserChunksSince(@Param("userId") Long userId, @Param("since") java.time.LocalDateTime since);

    @Query("select max(c.seq) from RecordingChunk c where c.recordingId = :recordingId")
    Integer findMaxSeq(@Param("recordingId") Long recordingId);

    @Query("select c.recordingId, c.status, count(c) from RecordingChunk c "
            + "where c.recordingId in :recordingIds group by c.recordingId, c.status")
    List<Object[]> countByStatusForRecordings(@Param("recordingIds") Collection<Long> recordingIds);
}
