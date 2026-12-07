package com.todtnwater.studynote.recording;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "recording_chunk")
public class RecordingChunk {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "recording_id", nullable = false)
    private Long recordingId;

    @Column(name = "seq", nullable = false)
    private int seq;

    @Column(name = "offset_ms", nullable = false)
    private long offsetMs;

    @Column(name = "lead_ms", nullable = false)
    private int leadMs;

    @Column(name = "tail_ms", nullable = false)
    private int tailMs;

    @Column(name = "audio_path", length = 500)
    private String audioPath;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "text", columnDefinition = "LONGTEXT")
    private String text;

    @Column(name = "detected_language", length = 10)
    private String detectedLanguage;

    @Column(name = "status", nullable = false, length = 20)
    private String status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public RecordingChunk() {
    }

    public RecordingChunk(Long recordingId, int seq, long offsetMs, String audioPath, long sizeBytes, LocalDateTime createdAt) {
        this.recordingId = recordingId;
        this.seq = seq;
        this.offsetMs = offsetMs;
        this.audioPath = audioPath;
        this.sizeBytes = sizeBytes;
        this.status = STATUS_PENDING;
        this.createdAt = createdAt;
    }

    public RecordingChunk(Long recordingId, int seq, long offsetMs, int leadMs, int tailMs,
                          String audioPath, long sizeBytes, LocalDateTime createdAt) {
        this(recordingId, seq, offsetMs, audioPath, sizeBytes, createdAt);
        this.leadMs = leadMs;
        this.tailMs = tailMs;
    }

    public Long getId() {
        return id;
    }

    public Long getRecordingId() {
        return recordingId;
    }

    public void setRecordingId(Long recordingId) {
        this.recordingId = recordingId;
    }

    public int getSeq() {
        return seq;
    }

    public void setSeq(int seq) {
        this.seq = seq;
    }

    public long getOffsetMs() {
        return offsetMs;
    }

    public void setOffsetMs(long offsetMs) {
        this.offsetMs = offsetMs;
    }

    public int getLeadMs() {
        return leadMs;
    }

    public void setLeadMs(int leadMs) {
        this.leadMs = leadMs;
    }

    public int getTailMs() {
        return tailMs;
    }

    public void setTailMs(int tailMs) {
        this.tailMs = tailMs;
    }

    public String getAudioPath() {
        return audioPath;
    }

    public void setAudioPath(String audioPath) {
        this.audioPath = audioPath;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public String getDetectedLanguage() {
        return detectedLanguage;
    }

    public void setDetectedLanguage(String detectedLanguage) {
        this.detectedLanguage = detectedLanguage;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
