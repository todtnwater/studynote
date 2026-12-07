package com.todtnwater.studynote.admin;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.todtnwater.studynote.worker.WorkerInfo;
import com.todtnwater.studynote.worker.WorkerRegistry;

/** 관리자 '작업 현황' 화면용 데이터: 워커 상태, 대기열 개수, 최근 작업. */
@Service
public class JobStatusService {

    // 워커는 일이 없으면 5초마다, 작업 중이면 60초마다 연락한다
    private static final long ONLINE_SECONDS_IDLE = 30;
    private static final long ONLINE_SECONDS_BUSY = 150;
    private static final int RECENT_LIMIT = 60;

    public record WorkerView(
            String workerId,
            LocalDateTime lastSeen,
            long secondsAgo,
            boolean online,
            Long currentJobId,
            WorkerInfo info) {
    }

    public record JobView(
            Long id,
            String type,
            String status,
            int attempts,
            String lockedBy,
            LocalDateTime createdAt,
            LocalDateTime startedAt,
            LocalDateTime updatedAt,
            Long waitSeconds,
            Long runSeconds,
            String error,
            Long recordingId,
            String recordingTitle,
            Integer chunkSeq) {
    }

    public record StatusView(
            List<WorkerView> workers,
            Map<String, Long> counts,
            long doneLast24h,
            long failedLast24h,
            List<JobView> recent) {
    }

    private final JdbcTemplate jdbc;
    private final WorkerRegistry workerRegistry;

    public JobStatusService(JdbcTemplate jdbc, WorkerRegistry workerRegistry) {
        this.jdbc = jdbc;
        this.workerRegistry = workerRegistry;
    }

    public StatusView status() {
        LocalDateTime now = LocalDateTime.now();

        List<WorkerView> workers = new ArrayList<>();
        for (WorkerRegistry.Entry e : workerRegistry.list()) {
            long ago = Math.max(0, Duration.between(e.lastSeen(), now).getSeconds());
            long limit = e.currentJobId() != null ? ONLINE_SECONDS_BUSY : ONLINE_SECONDS_IDLE;
            workers.add(new WorkerView(e.workerId(), e.lastSeen(), ago, ago <= limit, e.currentJobId(), e.info()));
        }

        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("PENDING", 0L);
        counts.put("RUNNING", 0L);
        counts.put("FAILED", 0L);
        counts.put("DONE", 0L);
        jdbc.query("SELECT status, COUNT(*) AS n FROM job GROUP BY status",
                rs -> {
                    counts.put(rs.getString("status"), rs.getLong("n"));
                });

        LocalDateTime dayAgo = now.minusHours(24);
        Long done24 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job WHERE status = 'DONE' AND updated_at > ?", Long.class, dayAgo);
        Long failed24 = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job WHERE status = 'FAILED' AND updated_at > ?", Long.class, dayAgo);

        List<JobView> recent = jdbc.query(
                "SELECT j.id, j.type, j.status, j.attempts, j.locked_by, j.created_at, j.started_at, j.updated_at, j.error, "
                        + "       COALESCE(r1.id, r2.id) AS recording_id, COALESCE(r1.title, r2.title) AS recording_title, "
                        + "       c.seq AS chunk_seq "
                        + "FROM job j "
                        + "LEFT JOIN recording_chunk c ON j.type = 'TRANSCRIBE' AND c.id = j.ref_id "
                        + "LEFT JOIN recording r1 ON r1.id = c.recording_id "
                        + "LEFT JOIN recording r2 ON j.type = 'SUMMARIZE' AND r2.id = j.ref_id "
                        + "ORDER BY j.id DESC LIMIT " + RECENT_LIMIT,
                (rs, i) -> {
                    LocalDateTime created = toLocal(rs.getTimestamp("created_at"));
                    LocalDateTime started = toLocal(rs.getTimestamp("started_at"));
                    LocalDateTime updated = toLocal(rs.getTimestamp("updated_at"));
                    String status = rs.getString("status");
                    Long wait = (created != null && started != null)
                            ? Math.max(0, Duration.between(created, started).getSeconds()) : null;
                    Long run = null;
                    if (started != null) {
                        LocalDateTime end = "RUNNING".equals(status) ? now : updated;
                        if (end != null) {
                            run = Math.max(0, Duration.between(started, end).getSeconds());
                        }
                    }
                    long recId = rs.getLong("recording_id");
                    Long recordingId = rs.wasNull() ? null : recId;
                    int seq = rs.getInt("chunk_seq");
                    Integer chunkSeq = rs.wasNull() ? null : seq;
                    String error = rs.getString("error");
                    if (error != null && error.length() > 500) {
                        error = error.substring(0, 500) + "…";
                    }
                    return new JobView(
                            rs.getLong("id"),
                            rs.getString("type"),
                            status,
                            rs.getInt("attempts"),
                            rs.getString("locked_by"),
                            created,
                            started,
                            updated,
                            wait,
                            run,
                            error,
                            recordingId,
                            rs.getString("recording_title"),
                            chunkSeq);
                });

        return new StatusView(workers, counts,
                done24 == null ? 0 : done24,
                failed24 == null ? 0 : failed24,
                recent);
    }

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
