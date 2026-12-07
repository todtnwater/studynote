package com.todtnwater.studynote.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.job.ClaimedJob;
import com.todtnwater.studynote.job.JobService;
import com.todtnwater.studynote.recording.ChunkAudio;
import com.todtnwater.studynote.recording.RecordingService;

@RestController
@RequestMapping("/api/worker")
public class WorkerController {

    private static final int MAX_WORKER_ID_LENGTH = 100;

    private final JobService jobService;
    private final RecordingService recordingService;
    private final WorkerRegistry workerRegistry;

    public WorkerController(JobService jobService, RecordingService recordingService, WorkerRegistry workerRegistry) {
        this.jobService = jobService;
        this.recordingService = recordingService;
        this.workerRegistry = workerRegistry;
    }

    @PostMapping("/claim")
    public ResponseEntity<ClaimResponse> claim(@RequestBody ClaimRequest req) {
        String workerId = requireWorkerId(req == null ? null : req.workerId());
        Optional<ClaimedJob> claimed = jobService.claim(workerId);
        workerRegistry.seen(workerId, req.info(), claimed.map(ClaimedJob::jobId).orElse(null));
        if (claimed.isEmpty()) {
            return ResponseEntity.noContent().build();
        }
        ClaimedJob job = claimed.get();
        return ResponseEntity.ok(new ClaimResponse(job.jobId(), job.type(), job.refId(), job.attempt(), job.payload()));
    }

    @GetMapping("/chunks/{chunkId}/audio")
    public ResponseEntity<byte[]> audio(@PathVariable("chunkId") Long chunkId) {
        ChunkAudio audio = recordingService.getChunkAudio(chunkId);
        byte[] data;
        try {
            data = Files.readAllBytes(audio.path());
        } catch (IOException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, "음성 파일을 찾을 수 없습니다");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Audio-Ext", audio.extension())
                .contentLength(data.length)
                .body(data);
    }

    @PostMapping("/jobs/{jobId}/heartbeat")
    public ResponseEntity<Void> heartbeat(@PathVariable("jobId") Long jobId, @RequestBody HeartbeatRequest req) {
        String workerId = requireWorkerId(req == null ? null : req.workerId());
        jobService.heartbeat(jobId, workerId);
        workerRegistry.seen(workerId, req.info(), jobId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/jobs/{jobId}/complete")
    public ResponseEntity<Void> complete(@PathVariable("jobId") Long jobId, @RequestBody CompleteRequest req) {
        String workerId = requireWorkerId(req == null ? null : req.workerId());
        jobService.complete(jobId, workerId, req.text(), req.detectedLanguage(), req.summary());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/jobs/{jobId}/fail")
    public ResponseEntity<Void> fail(@PathVariable("jobId") Long jobId, @RequestBody FailRequest req) {
        String workerId = requireWorkerId(req == null ? null : req.workerId());
        jobService.fail(jobId, workerId, req.error(), req.retryable());
        return ResponseEntity.noContent().build();
    }

    private static String requireWorkerId(String workerId) {
        if (workerId == null || workerId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "workerId가 필요합니다");
        }
        String trimmed = workerId.trim();
        return trimmed.length() > MAX_WORKER_ID_LENGTH ? trimmed.substring(0, MAX_WORKER_ID_LENGTH) : trimmed;
    }
}
