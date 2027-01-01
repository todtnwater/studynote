package com.todtnwater.studynote.recording;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.config.AppProperties;

/**
 * 실시간 자막: 녹음 중인 브라우저가 보낸 소리를 오멘의 자막 서버(worker/live_server.py)로 넘기고 글자를 돌려준다.
 * 녹음 화면의 "받아쓰기 전문"에 보여주려고 글자를 메모리에만 들고 있는다 (DB에는 저장하지 않음, 서버를 다시 켜면 사라짐).
 * STUDYNOTE_LIVE_URL이 비어 있으면 기능이 꺼진다.
 */
@RestController
@RequestMapping("/api/recordings/{id:\\d+}/live")
public class LiveCaptionController {

    private static final Logger log = LoggerFactory.getLogger(LiveCaptionController.class);
    private static final int MAX_BODY_BYTES = 40 * 16000 * 2;
    private static final int MAX_KEPT_RECORDINGS = 30;
    private static final int MAX_KEPT_LINES = 20000;

    /** 녹음 하나의 지금까지 나온 자막 */
    private static final class LiveText {
        private final List<String> lines = new ArrayList<>();
        private String partial = "";
        private long lastSeq = -1;
    }

    /** from번째 줄부터의 자막. 화면은 받은 줄 수를 from으로 보내 새 줄만 받아 간다. */
    public record LiveTextView(int from, int total, List<String> lines, String partial) {
    }

    private final Map<Long, LiveText> texts = new LinkedHashMap<>();

    private final RecordingRepository recordingRepository;
    private final CurrentUser currentUser;
    private final String liveUrl;
    private final String workerKey;
    private final ObjectMapper objectMapper;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public LiveCaptionController(RecordingRepository recordingRepository,
                                 CurrentUser currentUser,
                                 AppProperties appProperties,
                                 ObjectMapper objectMapper,
                                 @Value("${STUDYNOTE_LIVE_URL:}") String liveUrl) {
        this.recordingRepository = recordingRepository;
        this.currentUser = currentUser;
        this.objectMapper = objectMapper;
        this.liveUrl = liveUrl.trim().replaceAll("/+$", "");
        this.workerKey = appProperties.workerKey() == null ? "" : appProperties.workerKey();
    }

    @GetMapping
    public LiveTextView text(@PathVariable("id") Long id,
                             @RequestParam(value = "from", defaultValue = "0") int from) {
        requireOwned(id);
        synchronized (texts) {
            LiveText text = texts.get(id);
            if (text == null) {
                return new LiveTextView(0, 0, List.of(), "");
            }
            int start = from < 0 || from > text.lines.size() ? 0 : from;
            return new LiveTextView(start, text.lines.size(),
                    new ArrayList<>(text.lines.subList(start, text.lines.size())), text.partial);
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<String> push(@PathVariable("id") Long id,
                                       @RequestParam("seq") long seq,
                                       @RequestBody(required = false) byte[] pcm) {
        Recording recording = requireOwned(id);
        if (!Recording.STATUS_RECORDING.equals(recording.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "녹음 중인 상태가 아닙니다");
        }
        return forward(id, "", recording.getLanguage(), seq, pcm);
    }

    @PostMapping(value = "/end", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<String> end(@PathVariable("id") Long id,
                                      @RequestParam("seq") long seq,
                                      @RequestBody(required = false) byte[] pcm) {
        Recording recording = requireOwned(id);
        return forward(id, "/end", recording.getLanguage(), seq, pcm);
    }

    private void remember(Long id, long seq, String body) {
        JsonNode node;
        try {
            node = objectMapper.readTree(body);
        } catch (JsonProcessingException e) {
            return;
        }
        synchronized (texts) {
            LiveText text = texts.computeIfAbsent(id, key -> new LiveText());
            if (seq == text.lastSeq) {
                return; // 브라우저가 응답을 못 받아 다시 보낸 소리: 같은 줄을 두 번 쌓지 않는다
            }
            text.lastSeq = seq;
            for (JsonNode line : node.path("lines")) {
                if (text.lines.size() < MAX_KEPT_LINES) {
                    text.lines.add(line.asText());
                }
            }
            text.partial = node.path("partial").asText("");
            while (texts.size() > MAX_KEPT_RECORDINGS) {
                texts.remove(texts.keySet().iterator().next());
            }
        }
    }

    private Recording requireOwned(Long id) {
        if (liveUrl.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "실시간 자막이 꺼져 있습니다");
        }
        return recordingRepository.findByIdAndUserId(id, currentUser.id())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다"));
    }

    private ResponseEntity<String> forward(Long id, String suffix, String language, long seq, byte[] pcm) {
        byte[] body = pcm == null ? new byte[0] : pcm;
        if (body.length > MAX_BODY_BYTES || body.length % 2 != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "소리 데이터가 올바르지 않습니다");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(liveUrl + "/live/" + id + suffix))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", MediaType.APPLICATION_OCTET_STREAM_VALUE)
                .header("X-Worker-Key", workerKey)
                .header("X-Language", language == null || language.isBlank() ? "ko" : language)
                .header("X-Seq", Long.toString(seq))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "자막 요청이 중단되었습니다");
        } catch (IOException e) {
            log.debug("자막 서버 연결 실패: {}", e.toString());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "자막 서버에 연결할 수 없습니다");
        }
        if (response.statusCode() == 429) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "자막을 동시에 쓰는 사람이 많습니다");
        }
        if (response.statusCode() != 200) {
            log.warn("자막 서버 응답 {}: {}", response.statusCode(), response.body());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "자막 서버에서 오류가 났습니다");
        }
        remember(id, seq, response.body());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response.body());
    }
}
