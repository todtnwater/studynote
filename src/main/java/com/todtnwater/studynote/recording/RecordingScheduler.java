package com.todtnwater.studynote.recording;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RecordingScheduler {

    private static final Logger log = LoggerFactory.getLogger(RecordingScheduler.class);

    private final RecordingService recordingService;

    public RecordingScheduler(RecordingService recordingService) {
        this.recordingService = recordingService;
    }

    @Scheduled(fixedDelay = 60000)
    public void run() {
        endAbandonedRecordings();
        reconcileEndedRecordings();
    }

    private void endAbandonedRecordings() {
        List<Long> ids;
        try {
            ids = recordingService.findIdsByStatus(Recording.STATUS_RECORDING);
        } catch (RuntimeException e) {
            log.error("스케줄러: 녹음 중 목록 조회 실패", e);
            return;
        }
        for (Long id : ids) {
            try {
                String result = recordingService.autoEndIfAbandoned(id);
                if (result != null) {
                    log.info("스케줄러: 녹음 {} {}", id, result);
                }
            } catch (RuntimeException e) {
                log.error("스케줄러: 녹음 {} 강제 종료 처리 실패", id, e);
            }
        }
    }

    private void reconcileEndedRecordings() {
        List<Long> ids;
        try {
            ids = recordingService.findIdsByStatus(Recording.STATUS_ENDED);
        } catch (RuntimeException e) {
            log.error("스케줄러: 종료된 녹음 목록 조회 실패", e);
            return;
        }
        for (Long id : ids) {
            try {
                String result = recordingService.reconcileEnded(id);
                if (result != null) {
                    log.info("스케줄러: 녹음 {} {}", id, result);
                }
            } catch (RuntimeException e) {
                log.error("스케줄러: 녹음 {} 정리 실패", id, e);
            }
        }
    }
}
