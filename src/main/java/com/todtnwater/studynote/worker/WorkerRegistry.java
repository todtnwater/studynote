package com.todtnwater.studynote.worker;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/** 워커가 마지막으로 연락한 시각과 상태를 메모리에 들고 있는다 (서버 재시작하면 비었다가 5초 안에 다시 찬다). */
@Component
public class WorkerRegistry {

    public record Entry(String workerId, LocalDateTime lastSeen, WorkerInfo info, Long currentJobId) {
    }

    private static final int MAX_WORKERS = 50;

    private final Map<String, Entry> workers = new ConcurrentHashMap<>();

    public void seen(String workerId, WorkerInfo info, Long currentJobId) {
        Entry previous = workers.get(workerId);
        WorkerInfo keep = info != null ? info : (previous == null ? null : previous.info());
        if (previous == null && workers.size() >= MAX_WORKERS) {
            return;
        }
        workers.put(workerId, new Entry(workerId, LocalDateTime.now(), keep, currentJobId));
    }

    public List<Entry> list() {
        List<Entry> result = new ArrayList<>(workers.values());
        result.sort(Comparator.comparing(Entry::workerId));
        return result;
    }
}
