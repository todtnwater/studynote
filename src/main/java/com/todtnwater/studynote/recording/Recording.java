package com.todtnwater.studynote.recording;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "recording")
public class Recording {

    public static final String MODE_MIC = "MIC";
    public static final String MODE_ZOOM = "ZOOM";

    public static final String STATUS_RECORDING = "RECORDING";
    public static final String STATUS_ENDED = "ENDED";
    public static final String STATUS_SUMMARIZING = "SUMMARIZING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "page_id")
    private Long pageId;

    @Column(name = "title", nullable = false, length = 200)
    private String title;

    @Column(name = "mode", nullable = false, length = 10)
    private String mode;

    @Column(name = "language", length = 5)
    private String language;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;

    @Column(name = "ended_at")
    private LocalDateTime endedAt;

    @Column(name = "expected_chunks")
    private Integer expectedChunks;

    @Column(name = "transcript", columnDefinition = "LONGTEXT")
    private String transcript;

    @Column(name = "summary", columnDefinition = "LONGTEXT")
    private String summary;

    @Column(name = "error", columnDefinition = "TEXT")
    private String error;

    @Column(name = "last_chunk_at")
    private LocalDateTime lastChunkAt;

    public Recording() {
    }

    public Recording(Long userId, Long pageId, String title, String mode, String language, LocalDateTime startedAt) {
        this.userId = userId;
        this.pageId = pageId;
        this.title = title;
        this.mode = mode;
        this.language = language;
        this.status = STATUS_RECORDING;
        this.startedAt = startedAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getPageId() {
        return pageId;
    }

    public void setPageId(Long pageId) {
        this.pageId = pageId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getLanguage() {
        return language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(LocalDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public LocalDateTime getEndedAt() {
        return endedAt;
    }

    public void setEndedAt(LocalDateTime endedAt) {
        this.endedAt = endedAt;
    }

    public Integer getExpectedChunks() {
        return expectedChunks;
    }

    public void setExpectedChunks(Integer expectedChunks) {
        this.expectedChunks = expectedChunks;
    }

    public String getTranscript() {
        return transcript;
    }

    public void setTranscript(String transcript) {
        this.transcript = transcript;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public LocalDateTime getLastChunkAt() {
        return lastChunkAt;
    }

    public void setLastChunkAt(LocalDateTime lastChunkAt) {
        this.lastChunkAt = lastChunkAt;
    }
}
