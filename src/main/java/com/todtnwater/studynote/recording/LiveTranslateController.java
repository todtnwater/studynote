package com.todtnwater.studynote.recording;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.config.AppProperties;

/**
 * 실시간 자막 번역: 화면의 자막 줄을 오멘의 번역기(worker/translate_engine.py)로 넘기고 번역을 돌려준다.
 * 화면 표시용이라 아무것도 저장하지 않는다.
 */
@RestController
public class LiveTranslateController {

    private static final Logger log = LoggerFactory.getLogger(LiveTranslateController.class);
    private static final Set<String> LANGUAGES = Set.of("ko", "ja", "en");
    private static final int MAX_TEXTS = 20;
    private static final int MAX_TEXT_CHARS = 2000;

    /** source: 들린 언어, target: 번역할 언어, texts: 자막 줄 */
    public record TranslateRequest(String source, String target, List<String> texts) {
    }

    private final RecordingRepository recordingRepository;
    private final CurrentUser currentUser;
    private final ObjectMapper objectMapper;
    private final String liveUrl;
    private final String workerKey;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public LiveTranslateController(RecordingRepository recordingRepository,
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

    @PostMapping("/api/recordings/{id:\\d+}/live/translate")
    public ResponseEntity<String> translate(@PathVariable("id") Long id, @RequestBody TranslateRequest body) {
        if (liveUrl.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "번역이 꺼져 있습니다");
        }
        recordingRepository.findByIdAndUserId(id, currentUser.id())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "녹음을 찾을 수 없습니다"));
        if (!valid(body)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "번역 요청이 올바르지 않습니다");
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(
                    Map.of("source", body.source(), "target", body.target(), "texts", body.texts()));
        } catch (JsonProcessingException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "번역 요청이 올바르지 않습니다");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(liveUrl + "/translate"))
                .timeout(Duration.ofSeconds(25))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .header("X-Worker-Key", workerKey)
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "번역 요청이 중단되었습니다");
        } catch (IOException e) {
            log.debug("번역 서버 연결 실패: {}", e.toString());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "번역 서버에 연결할 수 없습니다");
        }
        if (response.statusCode() == 404 || response.statusCode() == 501) {
            throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "오멘에 번역기가 설치되지 않았습니다");
        }
        if (response.statusCode() != 200) {
            log.warn("번역 서버 응답 {}: {}", response.statusCode(), response.body());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "번역 서버에서 오류가 났습니다");
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response.body());
    }

    private static boolean valid(TranslateRequest body) {
        return body != null && body.source() != null && body.target() != null && body.texts() != null
                && LANGUAGES.contains(body.source()) && LANGUAGES.contains(body.target())
                && !body.source().equals(body.target())
                && !body.texts().isEmpty() && body.texts().size() <= MAX_TEXTS
                && body.texts().stream().allMatch(text -> text != null && text.length() <= MAX_TEXT_CHARS);
    }
}
