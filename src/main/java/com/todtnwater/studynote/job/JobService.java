package com.todtnwater.studynote.job;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.config.AppProperties;
import com.todtnwater.studynote.recording.RecordingService;

@Service
public class JobService {

    private static final Logger log = LoggerFactory.getLogger(JobService.class);

    private static final int MAX_CLAIM_ITERATIONS = 20;
    private static final String ATTEMPTS_EXCEEDED = "재시도 한도 초과";

    private final JobRepository jobRepository;
    private final RecordingService recordingService;
    private final AppProperties props;

    public JobService(JobRepository jobRepository, RecordingService recordingService, AppProperties props) {
        this.jobRepository = jobRepository;
        this.recordingService = recordingService;
        this.props = props;
    }

    @Transactional
    public Optional<ClaimedJob> claim(String workerId) {
        int maxAttempts = props.job().maxAttempts();
        int leaseMinutes = props.job().leaseMinutes();
        for (int i = 0; i < MAX_CLAIM_ITERATIONS; i++) {
            LocalDateTime now = LocalDateTime.now();
            Optional<Job> candidate = jobRepository.findNextClaimable(now.minusMinutes(leaseMinutes), now);
            if (candidate.isEmpty()) {
                return Optional.empty();
            }
            Job job = candidate.get();

            if (job.getAttempts() >= maxAttempts) {
                log.warn("작업 {} ({} ref={}) 재시도 한도 초과로 실패 처리", job.getId(), job.getType(), job.getRefId());
                job.markFailed(ATTEMPTS_EXCEEDED, now);
                failTarget(job, ATTEMPTS_EXCEEDED);
                jobRepository.flush();
                continue;
            }

            Optional<Map<String, Object>> payload = buildPayload(job);
            if (payload.isEmpty()) {
                log.info("작업 {} ({} ref={}) 대상이 없거나 이미 처리되어 완료 처리", job.getId(), job.getType(), job.getRefId());
                job.markDone(now);
                jobRepository.flush();
                continue;
            }

            job.markRunning(workerId, now);
            log.info("작업 {} ({} ref={}) → 워커 {} (시도 {})", job.getId(), job.getType(), job.getRefId(), workerId, job.getAttempts());
            return Optional.of(new ClaimedJob(job.getId(), job.getType(), job.getRefId(), job.getAttempts(), payload.get()));
        }
        return Optional.empty();
    }

    @Transactional
    public void complete(Long jobId, String workerId, String text, String detectedLanguage, String summary) {
        Job job = lockOwnedRunning(jobId, workerId);
        LocalDateTime now = LocalDateTime.now();
        if (Job.TYPE_TRANSCRIBE.equals(job.getType())) {
            recordingService.completeTranscription(job.getRefId(), text, detectedLanguage);
        } else if (Job.TYPE_SUMMARIZE.equals(job.getType())) {
            recordingService.completeSummary(job.getRefId(), summary);
        }
        job.markDone(now);
        log.info("작업 {} ({} ref={}) 완료 by {}", job.getId(), job.getType(), job.getRefId(), workerId);
    }

    @Transactional
    public void fail(Long jobId, String workerId, String error, boolean retryable) {
        Job job = lockOwnedRunning(jobId, workerId);
        LocalDateTime now = LocalDateTime.now();
        String message = (error == null || error.isBlank()) ? "알 수 없는 오류" : error;
        if (retryable && job.getAttempts() < props.job().maxAttempts()) {
            job.markRetry(message, now);
            long waitMinutes = (long) job.getAttempts() * job.getAttempts();
            log.warn("작업 {} ({} ref={}) 실패, {}분 뒤 재시도 (시도 {}): {}", job.getId(), job.getType(), job.getRefId(),
                    waitMinutes, job.getAttempts(), abbreviate(message));
        } else {
            job.markFailed(message, now);
            failTarget(job, message);
            log.warn("작업 {} ({} ref={}) 최종 실패 (시도 {}): {}", job.getId(), job.getType(), job.getRefId(),
                    job.getAttempts(), abbreviate(message));
        }
    }

    @Transactional
    public void heartbeat(Long jobId, String workerId) {
        Job job = lockOwnedRunning(jobId, workerId);
        job.heartbeat(LocalDateTime.now());
    }

    private Job lockOwnedRunning(Long jobId, String workerId) {
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "작업을 찾을 수 없습니다"));
        if (!job.isRunningBy(workerId)) {
            throw new ApiException(HttpStatus.CONFLICT, "이 워커가 처리 중인 작업이 아닙니다");
        }
        return job;
    }

    private Optional<Map<String, Object>> buildPayload(Job job) {
        if (Job.TYPE_TRANSCRIBE.equals(job.getType())) {
            return recordingService.buildTranscribePayload(job.getRefId());
        }
        if (Job.TYPE_SUMMARIZE.equals(job.getType())) {
            return recordingService.buildSummarizePayload(job.getRefId());
        }
        return Optional.empty();
    }

    private void failTarget(Job job, String error) {
        if (Job.TYPE_TRANSCRIBE.equals(job.getType())) {
            recordingService.failTranscription(job.getRefId());
        } else if (Job.TYPE_SUMMARIZE.equals(job.getType())) {
            recordingService.failSummary(job.getRefId(), error);
        }
    }

    private static String abbreviate(String s) {
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
