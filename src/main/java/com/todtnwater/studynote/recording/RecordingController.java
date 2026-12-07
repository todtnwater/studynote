package com.todtnwater.studynote.recording;

import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.common.StorageService;

@RestController
@RequestMapping("/api/recordings")
public class RecordingController {

    private static final Logger log = LoggerFactory.getLogger(RecordingController.class);

    private final RecordingService recordingService;
    private final StorageService storageService;
    private final CurrentUser currentUser;

    public RecordingController(RecordingService recordingService, StorageService storageService, CurrentUser currentUser) {
        this.recordingService = recordingService;
        this.storageService = storageService;
        this.currentUser = currentUser;
    }

    @PostMapping
    public RecordingDetail create(@RequestBody CreateRecordingRequest req) {
        return recordingService.create(currentUser.id(), req);
    }

    @GetMapping
    public List<RecordingSummary> list(@RequestParam(value = "pageId", required = false) Long pageId) {
        return recordingService.list(currentUser.id(), pageId);
    }

    @GetMapping("/active")
    public List<ActiveRecording> active() {
        return recordingService.active(currentUser.id());
    }

    @GetMapping("/{id:\\d+}")
    public RecordingDetail get(@PathVariable("id") Long id) {
        return recordingService.getDetail(currentUser.id(), id);
    }

    @PatchMapping("/{id}")
    public RecordingDetail update(@PathVariable("id") Long id, @RequestBody UpdateRecordingRequest req) {
        return recordingService.update(currentUser.id(), id, req);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") Long id) {
        recordingService.delete(currentUser.id(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/end")
    public RecordingDetail end(@PathVariable("id") Long id, @RequestBody EndRecordingRequest req) {
        return recordingService.end(currentUser.id(), id, req);
    }

    @PostMapping("/{id}/retry-summary")
    public RecordingDetail retrySummary(@PathVariable("id") Long id) {
        return recordingService.retrySummary(currentUser.id(), id);
    }

    @PostMapping(value = "/{id}/chunks", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ChunkUploadResponse uploadChunk(@PathVariable("id") Long id,
                                           @RequestParam("file") MultipartFile file,
                                           @RequestParam("seq") int seq,
                                           @RequestParam("offsetMs") long offsetMs,
                                           @RequestParam(value = "leadMs", required = false) Long leadMs,
                                           @RequestParam(value = "tailMs", required = false) Long tailMs) {
        Long userId = currentUser.id();
        int lead = RecordingService.clampOverlapMs(leadMs);
        int tail = RecordingService.clampOverlapMs(tailMs);
        String ext = recordingService.validateChunk(file, seq, offsetMs);

        Optional<ChunkUploadResponse> existing = recordingService.findExistingChunk(userId, id, seq);
        if (existing.isPresent()) {
            return existing.get();
        }

        String storedPath = storageService.store("audio", file, ext);
        try {
            ChunkAddResult result = recordingService.addChunk(userId, id, seq, offsetMs, lead, tail, storedPath, file.getSize());
            if (!result.created()) {
                storageService.deleteQuietly(storedPath);
            }
            return result.response();
        } catch (DataIntegrityViolationException e) {
            storageService.deleteQuietly(storedPath);
            log.info("조각 동시 업로드 충돌: recording={}, seq={} → 기존 조각 반환", id, seq);
            return recordingService.findExistingChunk(userId, id, seq)
                    .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "조각 저장 중 충돌이 발생했습니다. 다시 시도하세요"));
        } catch (RuntimeException e) {
            storageService.deleteQuietly(storedPath);
            throw e;
        }
    }
}
