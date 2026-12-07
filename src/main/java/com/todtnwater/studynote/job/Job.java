package com.todtnwater.studynote.job;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "job")
public class Job {

    public static final String TYPE_TRANSCRIBE = "TRANSCRIBE";
    public static final String TYPE_SUMMARIZE = "SUMMARIZE";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    public static final int PRIORITY_TRANSCRIBE = 10;
    public static final int PRIORITY_SUMMARIZE = 0;

    private static final int MAX_ERROR_LENGTH = 10000;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "type", nullable = false, length = 20)
    private String type;

    @Column(name = "ref_id", nullable = false)
    private Long refId;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "priority", nullable = false)
    private int priority;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "locked_by", length = 100)
    private String lockedBy;

    @Column(name = "locked_at")
    private LocalDateTime lockedAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "error", columnDefinition = "TEXT")
    private String error;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public Job() {
    }

    public Job(String type, Long refId, int priority) {
        LocalDateTime now = LocalDateTime.now();
        this.type = type;
        this.refId = refId;
        this.priority = priority;
        this.status = STATUS_PENDING;
        this.attempts = 0;
        this.createdAt = now;
        this.updatedAt = now;
    }

    /** 관리자 녹음의 작업은 이만큼 더해서, 다른 사용자의 어떤 작업보다 먼저 처리한다 (관리자 요약 > 남의 받아쓰기) */
    public static final int PRIORITY_ADMIN_BONUS = 100;

    public static Job transcribe(Long chunkId) {
        return transcribe(chunkId, false);
    }

    public static Job transcribe(Long chunkId, boolean adminOwner) {
        return new Job(TYPE_TRANSCRIBE, chunkId, PRIORITY_TRANSCRIBE + (adminOwner ? PRIORITY_ADMIN_BONUS : 0));
    }

    public static Job summarize(Long recordingId, boolean adminOwner) {
        return new Job(TYPE_SUMMARIZE, recordingId, PRIORITY_SUMMARIZE + (adminOwner ? PRIORITY_ADMIN_BONUS : 0));
    }

    public static Job summarize(Long recordingId) {
        return new Job(TYPE_SUMMARIZE, recordingId, PRIORITY_SUMMARIZE);
    }

    public static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > MAX_ERROR_LENGTH ? error.substring(0, MAX_ERROR_LENGTH) : error;
    }

    public void markRunning(String workerId, LocalDateTime now) {
        this.status = STATUS_RUNNING;
        this.lockedBy = workerId;
        this.lockedAt = now;
        this.startedAt = now;
        this.attempts = this.attempts + 1;
        this.updatedAt = now;
    }

    public void markDone(LocalDateTime now) {
        this.status = STATUS_DONE;
        this.error = null;
        this.updatedAt = now;
    }

    public void markFailed(String error, LocalDateTime now) {
        this.status = STATUS_FAILED;
        this.error = truncateError(error);
        this.updatedAt = now;
    }

    public void markRetry(String error, LocalDateTime now) {
        this.status = STATUS_PENDING;
        this.lockedBy = null;
        this.lockedAt = null;
        this.error = truncateError(error);
        this.updatedAt = now;
    }

    public void heartbeat(LocalDateTime now) {
        this.lockedAt = now;
        this.updatedAt = now;
    }

    public boolean isRunningBy(String workerId) {
        return STATUS_RUNNING.equals(status) && workerId != null && workerId.equals(lockedBy);
    }

    public Long getId() {
        return id;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Long getRefId() {
        return refId;
    }

    public void setRefId(Long refId) {
        this.refId = refId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public int getPriority() {
        return priority;
    }

    public void setPriority(int priority) {
        this.priority = priority;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public String getLockedBy() {
        return lockedBy;
    }

    public void setLockedBy(String lockedBy) {
        this.lockedBy = lockedBy;
    }

    public LocalDateTime getLockedAt() {
        return lockedAt;
    }

    public void setLockedAt(LocalDateTime lockedAt) {
        this.lockedAt = lockedAt;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public LocalDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(LocalDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
