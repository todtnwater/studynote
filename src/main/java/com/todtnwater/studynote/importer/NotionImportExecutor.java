package com.todtnwater.studynote.importer;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Notion 가져오기 전용 단일 스레드 ExecutorService를 감싼 빈.
 * ExecutorService 자체를 빈으로 노출하면 Spring Boot의 기본 applicationTaskExecutor 자동 설정이
 * 꺼질 수 있어(@ConditionalOnMissingBean(Executor.class)) 감싸서 등록함.
 */
public class NotionImportExecutor {

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread t = new Thread(runnable, "notion-import");
        t.setDaemon(true);
        return t;
    });

    public Future<?> submit(Runnable task) {
        return executor.submit(task);
    }

    /** 컨텍스트 종료 시 호출 (진행 중인 작업은 인터럽트 → 실패 처리). */
    public void shutdown() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
