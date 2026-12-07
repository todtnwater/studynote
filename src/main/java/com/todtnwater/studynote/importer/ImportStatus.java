package com.todtnwater.studynote.importer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 가져오기 작업 하나의 진행 상태 (백그라운드 스레드가 쓰고 요청 스레드가 읽음 → 메서드 동기화). */
public class ImportStatus {

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    public static final int MAX_WARNINGS = 200;

    private final String id;
    private final Long userId;
    private final Instant createdAt;
    private String status = RUNNING;
    private int pagesCreated;
    private int filesStored;
    private final List<String> warnings = new ArrayList<>();
    private int droppedWarnings;
    private String error;
    private List<Long> rootPageIds = List.of();

    public ImportStatus(String id, Long userId) {
        this.id = id;
        this.userId = userId;
        this.createdAt = Instant.now();
    }

    public String getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public synchronized boolean isRunning() {
        return RUNNING.equals(status);
    }

    public synchronized void addPagesCreated(int delta) {
        pagesCreated += delta;
    }

    public synchronized void setPagesCreated(int value) {
        pagesCreated = value;
    }

    public synchronized void addFilesStored(int delta) {
        filesStored += delta;
    }

    public synchronized void addWarning(String warning) {
        if (warning == null || warning.isBlank()) {
            return;
        }
        String w = warning.length() > 500 ? warning.substring(0, 500) + "…" : warning;
        if (warnings.size() < MAX_WARNINGS - 1) {
            warnings.add(w);
        } else {
            droppedWarnings++;
        }
    }

    public synchronized void done(List<Long> rootIds) {
        status = DONE;
        rootPageIds = List.copyOf(rootIds);
    }

    public synchronized void fail(String message) {
        status = FAILED;
        error = message;
        rootPageIds = List.of();
    }

    public synchronized ImportStatusResponse snapshot() {
        List<String> ws = new ArrayList<>(warnings);
        if (droppedWarnings > 0) {
            ws.add("그 밖의 경고 " + droppedWarnings + "건은 생략했습니다");
        }
        return new ImportStatusResponse(id, status, pagesCreated, filesStored, ws, error, rootPageIds);
    }

    public record ImportStatusResponse(
            String importId,
            String status,
            int pagesCreated,
            int filesStored,
            List<String> warnings,
            String error,
            List<Long> rootPageIds) {
    }
}
