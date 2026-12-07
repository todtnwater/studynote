package com.todtnwater.studynote.importer;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.todtnwater.studynote.common.ApiException;

/** 가져오기 상태 보관소 (메모리). 소유자 검사, 24시간 지나면 삭제. */
@Component
public class ImportStatusStore {

    private static final Duration TTL = Duration.ofHours(24);
    private static final String NOT_FOUND = "가져오기 작업을 찾을 수 없습니다";

    private final Map<String, ImportStatus> statuses = new ConcurrentHashMap<>();

    public ImportStatus create(Long userId) {
        purgeExpired();
        String id = UUID.randomUUID().toString();
        ImportStatus status = new ImportStatus(id, userId);
        statuses.put(id, status);
        return status;
    }

    public ImportStatus get(Long userId, String importId) {
        if (importId == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        ImportStatus status = statuses.get(importId);
        if (status == null || !Objects.equals(status.getUserId(), userId) || isExpired(status)) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return status;
    }

    public int countRunning(Long userId) {
        int count = 0;
        for (ImportStatus s : statuses.values()) {
            if (Objects.equals(s.getUserId(), userId) && s.isRunning()) {
                count++;
            }
        }
        return count;
    }

    public void remove(String importId) {
        statuses.remove(importId);
    }

    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 3_600_000L)
    public void purgeExpired() {
        statuses.values().removeIf(this::isExpired);
    }

    private boolean isExpired(ImportStatus status) {
        return !status.isRunning() && status.getCreatedAt().plus(TTL).isBefore(Instant.now());
    }
}
