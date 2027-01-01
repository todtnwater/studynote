package com.todtnwater.studynote.recording;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.StorageService;
import com.todtnwater.studynote.config.AppProperties;
import com.todtnwater.studynote.job.Job;
import com.todtnwater.studynote.job.JobRepository;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@Service
public class RecordingService {

    private static final Logger log = LoggerFactory.getLogger(RecordingService.class);

    public static final String FAILED_CHUNK_TEXT = "[이 구간 받아쓰기 실패]";
    public static final String EMPTY_SUMMARY = "(녹음된 내용 없음)";
    public static final long MAX_CHUNK_BYTES = 25L * 1024 * 1024;
    public static final long MAX_OVERLAP_MS = 30_000L;

    private static final DateTimeFormatter TITLE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Set<String> LANGUAGES = Set.of("ko", "ja", "en");
    private static final int MAX_TITLE_LENGTH = 200;
    private static final long LATE_CHUNK_GRACE_MINUTES = 30;
    private static final long FORCE_END_GRACE_MINUTES = 10;

    private final RecordingRepository recordingRepository;
    private final RecordingChunkRepository chunkRepository;
    private final JobRepository jobRepository;
    private final StorageService storageService;
    private final AppProperties props;
    private final UserRepository userRepository;

    /** 관리자가 아닌 사용자의 하루 녹음 한도(분). 0 이하면 한도 없음 */
    @Value("${studynote.recording.daily-limit-minutes:600}")
    private int dailyLimitMinutes = 600;

    public RecordingService(RecordingRepository recordingRepository,
                            RecordingChunkRepository chunkRepository,
                            JobRepository jobRepository,
                            StorageService storageService,
                            AppProperties props,
                            UserRepository userRepository) {
        this.recordingRepository = recordingRepository;
        this.chunkRepository = chunkRepository;
        this.jobRepository = jobRepository;
        this.storageService = storageService;
        this.props = props;
        this.userRepository = userRepository;
    }

    /** 녹음 주인이 관리자인지. 관리자 녹음의 작업은 GPU에서 항상 먼저 처리한다 */
    private boolean ownerIsAdmin(Long userId) {
        return userId != null && userRepository.findById(userId).map(User::isAdmin).orElse(false);
    }

    /** 새 녹음을 시작해도 되는지: 녹음 권한 + (관리자가 아니면) 오늘 쓴 시간이 한도 안인지 */
    private void requireMayStartRecording(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "녹음 권한이 없습니다"));
        if (!user.mayRecord()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "녹음 권한이 없습니다. 관리자에게 녹음 허용을 요청하세요");
        }
        if (user.isAdmin() || dailyLimitMinutes <= 0) {
            return;
        }
        int chunkMinutes = Math.max(1, props.recording().chunkMinutes());
        long usedMinutes = chunkRepository.countUserChunksSince(userId, LocalDate.now().atStartOfDay()) * chunkMinutes;
        if (usedMinutes + chunkMinutes > dailyLimitMinutes) {
            throw new ApiException(HttpStatus.FORBIDDEN,
                    "오늘 녹음 한도(" + (dailyLimitMinutes / 60) + "시간)를 다 썼습니다. 내일 다시 녹음할 수 있습니다");
        }
    }

    // ===================== 사용자 API =====================

    @Transactional
    public RecordingDetail create(Long userId, CreateRecordingRequest req) {
        if (req == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다");
        }
        String mode = req.mode() == null ? "" : req.mode().trim().toUpperCase(Locale.ROOT);
        if (!Recording.MODE_MIC.equals(mode) && !Recording.MODE_ZOOM.equals(mode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "녹음 방식은 MIC 또는 ZOOM이어야 합니다");
        }
        String language = normalizeLanguage(req.language());
        requireMayStartRecording(userId);
        if (req.pageId() != null) {
            requireOwnedPage(userId, req.pageId());
        }
        LocalDateTime now = LocalDateTime.now();
        String title = req.title() == null ? "" : req.title().trim();
        if (title.isEmpty()) {
            title = now.format(TITLE_FORMAT) + " 수업 녹음";
        }
        if (title.length() > MAX_TITLE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "제목은 200자 이하여야 합니다");
        }
        Recording recording = new Recording(userId, req.pageId(), title, mode, language, now);
        recordingRepository.save(recording);
        log.info("녹음 시작: id={}, user={}, mode={}", recording.getId(), userId, mode);
        return toDetail(recording);
    }

    @Transactional(readOnly = true)
    public RecordingDetail getDetail(Long userId, Long id) {
        return toDetail(findOwned(userId, id));
    }

    @Transactional(readOnly = true)
    public List<RecordingSummary> list(Long userId, Long pageId) {
        List<Recording> recordings = pageId == null
                ? recordingRepository.findByUserIdOrderByStartedAtDescIdDesc(userId)
                : recordingRepository.findByUserIdAndPageIdOrderByStartedAtDescIdDesc(userId, pageId);
        if (recordings.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (Recording r : recordings) {
            ids.add(r.getId());
        }
        Map<Long, long[]> counts = new HashMap<>();
        for (Object[] row : chunkRepository.countByStatusForRecordings(ids)) {
            Long recordingId = ((Number) row[0]).longValue();
            String status = (String) row[1];
            long count = ((Number) row[2]).longValue();
            long[] c = counts.computeIfAbsent(recordingId, k -> new long[2]);
            c[0] += count;
            if (RecordingChunk.STATUS_DONE.equals(status)) {
                c[1] += count;
            }
        }
        List<RecordingSummary> result = new ArrayList<>();
        for (Recording r : recordings) {
            long[] c = counts.getOrDefault(r.getId(), new long[2]);
            result.add(new RecordingSummary(r.getId(), r.getPageId(), r.getTitle(), r.getMode(), r.getStatus(),
                    r.getStartedAt(), r.getEndedAt(), c[0], c[1]));
        }
        return result;
    }

    @Transactional
    public RecordingDetail update(Long userId, Long id, UpdateRecordingRequest req) {
        Recording recording = lockOwned(userId, id);
        if (req == null) {
            return toDetail(recording);
        }
        if (req.title() != null) {
            String title = req.title().trim();
            if (title.isEmpty()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "제목을 입력하세요");
            }
            if (title.length() > MAX_TITLE_LENGTH) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "제목은 200자 이하여야 합니다");
            }
            recording.setTitle(title);
        }
        if (req.pageId() != null) {
            if (req.pageId() == -1L) {
                recording.setPageId(null);
            } else {
                requireOwnedPage(userId, req.pageId());
                recording.setPageId(req.pageId());
            }
        }
        return toDetail(recording);
    }

    @Transactional
    public void delete(Long userId, Long id) {
        Recording recording = lockOwned(userId, id);
        List<RecordingChunk> chunks = chunkRepository.findByRecordingIdOrderBySeqAsc(recording.getId());
        List<Long> chunkIds = new ArrayList<>();
        List<String> audioPaths = new ArrayList<>();
        for (RecordingChunk chunk : chunks) {
            chunkIds.add(chunk.getId());
            if (chunk.getAudioPath() != null) {
                audioPaths.add(chunk.getAudioPath());
            }
        }
        if (!chunkIds.isEmpty()) {
            jobRepository.deleteByTypeAndRefIds(Job.TYPE_TRANSCRIBE, chunkIds);
        }
        jobRepository.deleteByTypeAndRefId(Job.TYPE_SUMMARIZE, recording.getId());
        chunkRepository.deleteAll(chunks);
        recordingRepository.delete(recording);
        for (String path : audioPaths) {
            deleteFileAfterCommit(path);
        }
        log.info("녹음 삭제: id={}, chunks={}", id, chunks.size());
    }

    @Transactional
    public RecordingDetail end(Long userId, Long id, EndRecordingRequest req) {
        Integer requested = req == null ? null : req.lastSeq();
        if (requested != null && (requested < -1 || requested >= maxSeqExclusive())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "lastSeq 값이 올바르지 않습니다");
        }
        Recording recording = lockOwned(userId, id);
        int lastSeq;
        if (requested != null) {
            lastSeq = requested;
        } else {
            // 녹음하던 브라우저를 잃어버린 경우(새로고침·탭 닫힘·다른 컴퓨터): 서버에 올라온 조각까지로 끝낸다
            Integer maxSeq = chunkRepository.findMaxSeq(recording.getId());
            lastSeq = maxSeq == null ? -1 : maxSeq;
        }
        if (!Recording.STATUS_RECORDING.equals(recording.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "녹음 중인 상태가 아닙니다");
        }
        recording.setStatus(Recording.STATUS_ENDED);
        recording.setEndedAt(LocalDateTime.now());
        recording.setExpectedChunks(lastSeq + 1);
        log.info("녹음 종료: id={}, expectedChunks={}", id, lastSeq + 1);
        checkReadyForSummary(recording.getId());
        return toDetail(recording);
    }

    /** 내 녹음 중 아직 RECORDING 상태인 것들 (최신순) */
    @Transactional(readOnly = true)
    public List<ActiveRecording> active(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        List<ActiveRecording> out = new ArrayList<>();
        for (Recording r : recordingRepository.findByUserIdAndStatusOrderByStartedAtDescIdDesc(userId, Recording.STATUS_RECORDING)) {
            Integer maxSeq = chunkRepository.findMaxSeq(r.getId());
            long elapsed = Math.max(0, java.time.Duration.between(r.getStartedAt(), now).toMillis());
            long remaining = Math.max(0, java.time.Duration.between(now, maxEndAt(r)).toMillis());
            Long sinceLast = r.getLastChunkAt() == null ? null
                    : Math.max(0, java.time.Duration.between(r.getLastChunkAt(), now).toMillis());
            out.add(new ActiveRecording(r.getId(), r.getPageId(), r.getTitle(), r.getMode(), r.getLanguage(),
                    r.getStartedAt(), r.getLastChunkAt(), elapsed, remaining, sinceLast,
                    chunkRepository.countByRecordingId(r.getId()), maxSeq == null ? 0 : maxSeq + 1, maxSeqExclusive()));
        }
        return out;
    }

    @Transactional
    public RecordingDetail retrySummary(Long userId, Long id) {
        Recording recording = lockOwned(userId, id);
        String status = recording.getStatus();
        if (!Recording.STATUS_FAILED.equals(status) && !Recording.STATUS_DONE.equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "완료되었거나 실패한 녹음만 요약을 다시 할 수 있습니다");
        }
        List<RecordingChunk> chunks = chunkRepository.findByRecordingIdOrderBySeqAsc(recording.getId());
        recording.setTranscript(buildTranscript(chunks));
        recording.setStatus(Recording.STATUS_SUMMARIZING);
        recording.setError(null);
        jobRepository.save(Job.summarize(recording.getId(), ownerIsAdmin(recording.getUserId())));
        log.info("요약 재시도 등록: recording={}", id);
        return toDetail(recording);
    }

    // ===================== 조각 업로드 =====================

    /**
     * 업로드 전 검증. 저장할 확장자를 돌려준다.
     */
    public String validateChunk(MultipartFile file, int seq, long offsetMs) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "빈 파일입니다");
        }
        if (file.getSize() > MAX_CHUNK_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "음성 조각은 25MB 이하여야 합니다");
        }
        if (seq < 0 || seq >= maxSeqExclusive()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "조각 번호가 올바르지 않습니다");
        }
        if (offsetMs < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "조각 시작 위치가 올바르지 않습니다");
        }
        return extensionFor(file.getContentType());
    }

    /**
     * 조각 겹침 길이(ms). 보내지 않은 옛 클라이언트는 0(겹침 없음), 범위는 0~30초로 자른다.
     */
    public static int clampOverlapMs(Long value) {
        if (value == null || value <= 0) {
            return 0;
        }
        return (int) Math.min(value, MAX_OVERLAP_MS);
    }

    public static String extensionFor(String contentType) {
        if (contentType == null) {
            throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 음성 형식입니다");
        }
        String base = contentType;
        int semicolon = base.indexOf(';');
        if (semicolon >= 0) {
            base = base.substring(0, semicolon);
        }
        base = base.trim().toLowerCase(Locale.ROOT);
        switch (base) {
            case "audio/webm":
                return "webm";
            case "audio/ogg":
                return "ogg";
            case "audio/mp4":
            case "audio/x-m4a":
                return "m4a";
            default:
                throw new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 음성 형식입니다");
        }
    }

    @Transactional(readOnly = true)
    public Optional<ChunkUploadResponse> findExistingChunk(Long userId, Long recordingId, int seq) {
        findOwned(userId, recordingId);
        return chunkRepository.findByRecordingIdAndSeq(recordingId, seq)
                .map(c -> new ChunkUploadResponse(c.getId(), c.getSeq()));
    }

    /**
     * 이미 저장된 파일(audioPath)로 조각 + TRANSCRIBE 작업을 만든다.
     * created=false면 같은 seq가 이미 있으므로 호출자가 저장한 파일을 지워야 한다.
     * 동시 삽입 충돌 시 DataIntegrityViolationException이 그대로 밖으로 나간다(트랜잭션 롤백).
     */
    @Transactional
    public ChunkAddResult addChunk(Long userId, Long recordingId, int seq, long offsetMs, String audioPath, long sizeBytes) {
        return addChunk(userId, recordingId, seq, offsetMs, 0, 0, audioPath, sizeBytes);
    }

    @Transactional
    public ChunkAddResult addChunk(Long userId, Long recordingId, int seq, long offsetMs, int leadMs, int tailMs,
                                   String audioPath, long sizeBytes) {
        Recording recording = lockOwned(userId, recordingId);
        Optional<RecordingChunk> existing = chunkRepository.findByRecordingIdAndSeq(recordingId, seq);
        if (existing.isPresent()) {
            RecordingChunk c = existing.get();
            return new ChunkAddResult(new ChunkUploadResponse(c.getId(), c.getSeq()), false);
        }
        String status = recording.getStatus();
        if (!Recording.STATUS_RECORDING.equals(status) && !Recording.STATUS_ENDED.equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 처리가 시작된 녹음에는 조각을 추가할 수 없습니다");
        }
        LocalDateTime now = LocalDateTime.now();
        RecordingChunk chunk = new RecordingChunk(recordingId, seq, offsetMs, leadMs, tailMs, audioPath, sizeBytes, now);
        chunkRepository.saveAndFlush(chunk);
        jobRepository.save(Job.transcribe(chunk.getId(), ownerIsAdmin(recording.getUserId())));
        recording.setLastChunkAt(now);
        return new ChunkAddResult(new ChunkUploadResponse(chunk.getId(), chunk.getSeq()), true);
    }

    // ===================== 워커 연동 =====================

    @Transactional(readOnly = true)
    public ChunkAudio getChunkAudio(Long chunkId) {
        RecordingChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "음성 조각을 찾을 수 없습니다"));
        String audioPath = chunk.getAudioPath();
        if (audioPath == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "음성 파일을 찾을 수 없습니다");
        }
        Path path = storageService.resolve(audioPath);
        if (!Files.isRegularFile(path)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "음성 파일을 찾을 수 없습니다");
        }
        String fileName = path.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        String ext = dot >= 0 ? fileName.substring(dot + 1) : "bin";
        return new ChunkAudio(path, ext);
    }

    @Transactional
    public Optional<Map<String, Object>> buildTranscribePayload(Long chunkId) {
        Optional<RecordingChunk> chunkOpt = chunkRepository.findById(chunkId);
        if (chunkOpt.isEmpty()) {
            return Optional.empty();
        }
        RecordingChunk chunk = chunkOpt.get();
        if (!RecordingChunk.STATUS_PENDING.equals(chunk.getStatus())) {
            return Optional.empty();
        }
        Optional<Recording> recordingOpt = recordingRepository.findById(chunk.getRecordingId());
        if (recordingOpt.isEmpty()) {
            return Optional.empty();
        }
        Recording recording = recordingOpt.get();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("chunkId", chunk.getId());
        payload.put("recordingId", recording.getId());
        payload.put("seq", chunk.getSeq());
        payload.put("offsetMs", chunk.getOffsetMs());
        payload.put("leadMs", chunk.getLeadMs());
        payload.put("tailMs", chunk.getTailMs());
        payload.put("language", recording.getLanguage());
        payload.put("audioUrl", "/api/worker/chunks/" + chunk.getId() + "/audio");
        return Optional.of(payload);
    }

    @Transactional
    public Optional<Map<String, Object>> buildSummarizePayload(Long recordingId) {
        Optional<Recording> recordingOpt = recordingRepository.findById(recordingId);
        if (recordingOpt.isEmpty()) {
            return Optional.empty();
        }
        Recording recording = recordingOpt.get();
        if (!Recording.STATUS_SUMMARIZING.equals(recording.getStatus())) {
            return Optional.empty();
        }
        List<Map<String, Object>> chunkList = new ArrayList<>();
        for (RecordingChunk chunk : chunkRepository.findByRecordingIdOrderBySeqAsc(recordingId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("seq", chunk.getSeq());
            item.put("offsetMs", chunk.getOffsetMs());
            item.put("text", chunkText(chunk));
            chunkList.add(item);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("recordingId", recording.getId());
        payload.put("title", recording.getTitle());
        payload.put("chunks", chunkList);
        return Optional.of(payload);
    }

    @Transactional
    public void completeTranscription(Long chunkId, String text, String detectedLanguage) {
        Optional<RecordingChunk> chunkOpt = chunkRepository.findById(chunkId);
        if (chunkOpt.isEmpty()) {
            return;
        }
        RecordingChunk chunk = chunkOpt.get();
        chunk.setText(text == null ? "" : text);
        chunk.setDetectedLanguage(truncate(detectedLanguage, 10));
        chunk.setStatus(RecordingChunk.STATUS_DONE);
        String audioPath = chunk.getAudioPath();
        chunk.setAudioPath(null);
        deleteFileAfterCommit(audioPath);
        checkReadyForSummary(chunk.getRecordingId());
    }

    @Transactional
    public void failTranscription(Long chunkId) {
        Optional<RecordingChunk> chunkOpt = chunkRepository.findById(chunkId);
        if (chunkOpt.isEmpty()) {
            return;
        }
        RecordingChunk chunk = chunkOpt.get();
        chunk.setStatus(RecordingChunk.STATUS_FAILED);
        // 음성 파일은 지우지 않는다. 관리자가 '다시 받아쓰기'로 되살릴 수 있게 남겨 둔다 (녹음을 지우면 같이 지워진다)
        log.warn("조각 받아쓰기 실패(음성 보관): chunk={}, recording={}, seq={}", chunk.getId(), chunk.getRecordingId(), chunk.getSeq());
        checkReadyForSummary(chunk.getRecordingId());
    }

    /**
     * 관리자용: 받아쓰기에 실패한 조각을 다시 대기열에 넣는다.
     * 녹음이 이미 요약까지 끝났으면(DONE/FAILED) ENDED로 되돌려, 이 조각이 끝나는 대로 받아쓰기를 다시 조립하고 요약을 새로 만든다.
     */
    @Transactional
    public void retryFailedChunk(Long chunkId) {
        RecordingChunk chunk = chunkRepository.findById(chunkId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "음성 조각을 찾을 수 없습니다"));
        if (!RecordingChunk.STATUS_FAILED.equals(chunk.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "받아쓰기에 실패한 조각만 다시 받아쓸 수 있습니다");
        }
        String audioPath = chunk.getAudioPath();
        if (audioPath == null || !Files.isRegularFile(storageService.resolve(audioPath))) {
            throw new ApiException(HttpStatus.GONE, "이 조각의 음성 파일이 남아 있지 않아 다시 받아쓸 수 없습니다");
        }
        Recording recording = recordingRepository.findByIdForUpdate(chunk.getRecordingId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다"));
        String status = recording.getStatus();
        if (Recording.STATUS_SUMMARIZING.equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "요약 중인 녹음입니다. 요약이 끝난 뒤 다시 시도하세요");
        }
        if (Recording.STATUS_DONE.equals(status) || Recording.STATUS_FAILED.equals(status)) {
            recording.setStatus(Recording.STATUS_ENDED);
            recording.setError(null);
        }
        chunk.setStatus(RecordingChunk.STATUS_PENDING);
        chunk.setText(null);
        jobRepository.save(Job.transcribe(chunk.getId(), ownerIsAdmin(recording.getUserId())));
        log.info("조각 다시 받아쓰기 등록: chunk={}, recording={}, seq={}", chunk.getId(), recording.getId(), chunk.getSeq());
    }

    @Transactional
    public void completeSummary(Long recordingId, String summary) {
        Optional<Recording> recordingOpt = recordingRepository.findByIdForUpdate(recordingId);
        if (recordingOpt.isEmpty()) {
            return;
        }
        Recording recording = recordingOpt.get();
        recording.setSummary(summary == null ? "" : summary);
        recording.setStatus(Recording.STATUS_DONE);
        recording.setError(null);
        log.info("요약 완료: recording={}", recordingId);
    }

    @Transactional
    public void failSummary(Long recordingId, String error) {
        Optional<Recording> recordingOpt = recordingRepository.findByIdForUpdate(recordingId);
        if (recordingOpt.isEmpty()) {
            return;
        }
        Recording recording = recordingOpt.get();
        recording.setStatus(Recording.STATUS_FAILED);
        recording.setError(Job.truncateError(error));
        log.warn("요약 실패: recording={}", recordingId);
    }

    /**
     * fan-in 검사. 녹음 행을 잠그고, 모든 조각이 끝났으면 받아쓰기를 조립하고 SUMMARIZE 작업을 만든다.
     * 트랜잭션 안에서 호출되어야 한다(외부 호출 시 자체 트랜잭션).
     */
    @Transactional
    public void checkReadyForSummary(Long recordingId) {
        Optional<Recording> recordingOpt = recordingRepository.findByIdForUpdate(recordingId);
        if (recordingOpt.isEmpty()) {
            return;
        }
        Recording recording = recordingOpt.get();
        if (!Recording.STATUS_ENDED.equals(recording.getStatus()) || recording.getExpectedChunks() == null) {
            return;
        }
        List<RecordingChunk> chunks = chunkRepository.findByRecordingIdOrderBySeqAsc(recordingId);
        long done = 0;
        long failed = 0;
        long pending = 0;
        for (RecordingChunk chunk : chunks) {
            if (RecordingChunk.STATUS_DONE.equals(chunk.getStatus())) {
                done++;
            } else if (RecordingChunk.STATUS_FAILED.equals(chunk.getStatus())) {
                failed++;
            } else {
                pending++;
            }
        }
        if (done + failed < recording.getExpectedChunks() || pending > 0) {
            return;
        }
        if (chunks.isEmpty()) {
            recording.setTranscript("");
            recording.setSummary(EMPTY_SUMMARY);
            recording.setStatus(Recording.STATUS_DONE);
            log.info("녹음 {}: 조각이 없어 바로 완료 처리", recordingId);
            return;
        }
        recording.setTranscript(buildTranscript(chunks));
        recording.setStatus(Recording.STATUS_SUMMARIZING);
        recording.setError(null);
        jobRepository.save(Job.summarize(recordingId, ownerIsAdmin(recording.getUserId())));
        log.info("녹음 {}: 받아쓰기 조립 완료(조각 {}개, 실패 {}개), 요약 작업 등록", recordingId, chunks.size(), failed);
    }

    // ===================== 스케줄러용 =====================

    @Transactional(readOnly = true)
    public List<Long> findIdsByStatus(String status) {
        return recordingRepository.findIdsByStatus(status);
    }

    /**
     * RECORDING 상태인데 최대 시간 + 10분을 넘겼거나 조각이 staleMinutes 동안 오지 않았으면 강제 종료.
     * 처리했으면 사유 문자열, 아니면 null.
     */
    @Transactional
    public String autoEndIfAbandoned(Long recordingId) {
        Optional<Recording> recordingOpt = recordingRepository.findByIdForUpdate(recordingId);
        if (recordingOpt.isEmpty()) {
            return null;
        }
        Recording recording = recordingOpt.get();
        if (!Recording.STATUS_RECORDING.equals(recording.getStatus())) {
            return null;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime hardLimit = maxEndAt(recording).plusMinutes(FORCE_END_GRACE_MINUTES);
        LocalDateTime lastActivity = recording.getLastChunkAt() != null ? recording.getLastChunkAt() : recording.getStartedAt();
        LocalDateTime staleLimit = lastActivity.plusMinutes(props.recording().staleMinutes());
        String reason;
        if (now.isAfter(hardLimit)) {
            reason = "최대 녹음 시간 초과";
        } else if (now.isAfter(staleLimit)) {
            reason = "조각이 " + props.recording().staleMinutes() + "분 동안 도착하지 않음";
        } else {
            return null;
        }
        Integer maxSeq = chunkRepository.findMaxSeq(recordingId);
        int expected = maxSeq == null ? 0 : maxSeq + 1;
        recording.setStatus(Recording.STATUS_ENDED);
        recording.setEndedAt(now);
        recording.setExpectedChunks(expected);
        checkReadyForSummary(recordingId);
        return reason + " → 강제 종료 (expectedChunks=" + expected + ")";
    }

    /**
     * ENDED 상태에서 종료 후 30분이 지나도 조각이 모자라면 expected_chunks를 실제 조각 수로 낮추고 fan-in 검사.
     * 바꾼 내용이 있으면 설명 문자열, 아니면 null.
     */
    @Transactional
    public String reconcileEnded(Long recordingId) {
        Optional<Recording> recordingOpt = recordingRepository.findByIdForUpdate(recordingId);
        if (recordingOpt.isEmpty()) {
            return null;
        }
        Recording recording = recordingOpt.get();
        if (!Recording.STATUS_ENDED.equals(recording.getStatus())) {
            return null;
        }
        String action = null;
        LocalDateTime endedAt = recording.getEndedAt() != null ? recording.getEndedAt() : recording.getStartedAt();
        if (LocalDateTime.now().isAfter(endedAt.plusMinutes(LATE_CHUNK_GRACE_MINUTES))) {
            long actual = chunkRepository.countByRecordingId(recordingId);
            Integer expected = recording.getExpectedChunks();
            if (expected == null || actual < expected) {
                recording.setExpectedChunks((int) actual);
                action = "늦은 조각 대기 종료: expectedChunks " + expected + " → " + actual;
            }
        }
        checkReadyForSummary(recordingId);
        if (!Recording.STATUS_ENDED.equals(recording.getStatus())) {
            String transition = "상태 " + recording.getStatus() + "(으)로 전환";
            action = action == null ? transition : action + ", " + transition;
        }
        return action;
    }

    // ===================== 내부 도우미 =====================

    public static String formatOffset(long offsetMs) {
        long totalSeconds = Math.max(0, offsetMs) / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        return String.format("%02d:%02d:%02d", hours, minutes, seconds);
    }

    private String buildTranscript(List<RecordingChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        for (RecordingChunk chunk : chunks) {
            sb.append('[').append(formatOffset(chunk.getOffsetMs())).append("]\n")
                    .append(chunkText(chunk))
                    .append("\n\n");
        }
        return sb.toString();
    }

    private static String chunkText(RecordingChunk chunk) {
        if (RecordingChunk.STATUS_FAILED.equals(chunk.getStatus())) {
            return FAILED_CHUNK_TEXT;
        }
        return chunk.getText() == null ? "" : chunk.getText();
    }

    private RecordingDetail toDetail(Recording r) {
        long total = 0;
        long done = 0;
        long failed = 0;
        if (r.getId() != null) {
            total = chunkRepository.countByRecordingId(r.getId());
            done = chunkRepository.countByRecordingIdAndStatus(r.getId(), RecordingChunk.STATUS_DONE);
            failed = chunkRepository.countByRecordingIdAndStatus(r.getId(), RecordingChunk.STATUS_FAILED);
        }
        return new RecordingDetail(r.getId(), r.getPageId(), r.getTitle(), r.getMode(), r.getLanguage(), r.getStatus(),
                r.getStartedAt(), r.getEndedAt(), maxEndAt(r), total, done, failed, r.getExpectedChunks(),
                r.getTranscript(), r.getSummary(), r.getError());
    }

    private LocalDateTime maxEndAt(Recording r) {
        return r.getStartedAt().plusHours(props.recording().maxHours());
    }

    private int maxSeqExclusive() {
        int chunkMinutes = Math.max(1, props.recording().chunkMinutes());
        return props.recording().maxHours() * 60 / chunkMinutes + 2;
    }

    private Recording findOwned(Long userId, Long id) {
        return recordingRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다"));
    }

    private Recording lockOwned(Long userId, Long id) {
        Recording recording = recordingRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다"));
        if (!recording.getUserId().equals(userId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다");
        }
        return recording;
    }

    private void requireOwnedPage(Long userId, Long pageId) {
        if (recordingRepository.countOwnedPage(pageId, userId) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "페이지를 찾을 수 없습니다");
        }
    }

    private static String normalizeLanguage(String language) {
        if (language == null) {
            return null;
        }
        String value = language.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.equals("auto")) {
            return null;
        }
        if (!LANGUAGES.contains(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "언어는 ko, ja, en 중 하나이거나 비워 두어야 합니다");
        }
        return value;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    private void deleteFileAfterCommit(String relativePath) {
        if (relativePath == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    storageService.deleteQuietly(relativePath);
                }
            });
        } else {
            storageService.deleteQuietly(relativePath);
        }
    }
}
