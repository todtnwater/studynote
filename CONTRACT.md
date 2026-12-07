# StudyNote 계약서 (모든 작업자 공통 — 이 문서가 기준)

수업 녹음 → 받아쓰기 → 요약 → 노션식 페이지에 정리하는 개인용(비공개) 사이트.
홈서버(GPU 없음)에서 Spring Boot + MySQL 8, 오멘16 노트북(RTX 5060 8GB)이 Python 워커로 받아쓰기·요약 처리.

## 0. 공통 규칙

- Java 17, Spring Boot 3.3.5, Maven, 패키지 루트 `com.todtnwater.studynote`
- Lombok 사용 금지. 생성자/게터 직접 작성. DTO는 Java `record`.
- 코드 생략 금지: `...`, "기존 코드 유지" 같은 주석 금지. 모든 파일은 완전한 내용.
- 시간: `LocalDateTime` (서버 기본 타임존 Asia/Seoul, 메인 클래스에서 설정됨). JSON 직렬화는 ISO 문자열 (`2026-11-19T14:08:00`).
- JPA: `ddl-auto: none`. 스키마는 `schema.sql`이 유일한 정의. 엔티티 필드는 아래 컬럼과 1:1.
- 에러: 서비스/컨트롤러는 `throw new ApiException(HttpStatus.X, "한국어 메시지")`. 응답 바디는 `{"error": "메시지"}` (GlobalExceptionHandler가 처리, 이미 작성됨).
- 현재 로그인 사용자: `CurrentUser` 빈 주입 후 `currentUser.id()` (이미 작성됨). 모든 사용자 데이터 API는 소유자(user_id) 검사 필수. 남의 것 접근 시 404 (`"페이지를 찾을 수 없습니다"` 식).
- 파일 저장: `StorageService` (이미 작성됨) 사용. DB에는 저장소 기준 상대경로만 저장.
- 설정값: `AppProperties` (이미 작성됨) 주입.
- 트랜잭션: 쓰기 서비스 메서드에 `@Transactional`.
- 프론트 API 호출은 세션 쿠키 + CSRF 헤더. CSRF 토큰은 각 Thymeleaf 페이지 `<meta name="_csrf" th:content="${_csrf.token}">`, `<meta name="_csrf_header" th:content="${_csrf.headerName}">`에서 JS가 읽어 보냄.

## 1. 이미 작성된 공통 파일 (수정 금지, 사용만)

```
pom.xml
src/main/resources/application.yml
src/main/resources/schema.sql
src/main/java/com/todtnwater/studynote/StudyNoteApplication.java   (@SpringBootApplication, @EnableScheduling, @ConfigurationPropertiesScan)
.../config/AppProperties.java       record AppProperties(String storageDir, String workerKey, boolean signupEnabled,
                                                         Recording recording, Job job)
                                      record Recording(int maxHours, int chunkMinutes, int staleMinutes)
                                      record Job(int leaseMinutes, int maxAttempts)
.../common/ApiException.java        new ApiException(HttpStatus status, String message), getStatus()
.../common/GlobalExceptionHandler.java
.../common/CurrentUser.java         @Component; Long id() — 미로그인 시 ApiException 401
.../common/StorageService.java      String store(String category, MultipartFile file, String extension)
                                      String storeBytes(String category, byte[] data, String extension)
                                      Path resolve(String relativePath)   (경로 탈출 검사 포함)
                                      void deleteQuietly(String relativePath)
.../user/User.java                  @Entity users: id, username, passwordHash, displayName, createdAt (게터/세터)
.../user/UserRepository.java        Optional<User> findByUsername(String), boolean existsByUsername(String)
.../user/AppUserDetails.java        implements UserDetails; getId(), getDisplayName(); 생성자 AppUserDetails(User)
```

## 2. DB 스키마 (schema.sql 요약)

- `users(id, username UNIQUE, password_hash, display_name, created_at)`
- `page(id, user_id, parent_id NULL, title, content LONGTEXT(마크다운), sort_order INT, created_at, updated_at)` FULLTEXT(title, content) ngram
- `upload_file(id, user_id, stored_path, original_name, content_type, size_bytes, created_at)` — 이미지
- `recording(id, user_id, page_id NULL, title, mode, language NULL, status, started_at, ended_at NULL, expected_chunks NULL, transcript LONGTEXT NULL, summary LONGTEXT NULL, error TEXT NULL, last_chunk_at NULL)` FULLTEXT(title, transcript, summary) ngram
- `recording_chunk(id, recording_id, seq, offset_ms BIGINT, audio_path NULL, size_bytes, text LONGTEXT NULL, detected_language NULL, status, created_at)` UNIQUE(recording_id, seq)
- `job(id, type, ref_id, status, priority, attempts, locked_by NULL, locked_at NULL, error TEXT NULL, created_at, updated_at)`

상태값 (문자열 그대로 저장):
- recording.mode: `MIC` | `ZOOM`
- recording.status: `RECORDING` → `ENDED` → `SUMMARIZING` → `DONE` / `FAILED`
- recording_chunk.status: `PENDING` | `DONE` | `FAILED`
- job.type: `TRANSCRIBE`(ref_id = chunk.id, priority 10) | `SUMMARIZE`(ref_id = recording.id, priority 0)
- job.status: `PENDING` | `RUNNING` | `DONE` | `FAILED`

## 3. 작업자별 담당 (자기 파일만 작성)

### A. 인증·보안 (`auth`, `config/SecurityConfig`)
- `config/SecurityConfig.java`
  - `/login`, `/signup`, `/css/**`, `/js/**`, `/favicon.ico`, `/error` permitAll
  - `/api/worker/**` : 세션 인증 아님. `WorkerKeyFilter`가 `X-Worker-Key` 헤더 == `app.worker-key` 검사(상수시간 비교, 키 미설정/불일치 시 401 JSON `{"error":"워커 인증 실패"}`). 통과 시 `ROLE_WORKER` 권한의 인증 토큰 설정. CSRF 제외. 세션 생성 안 함.
  - 나머지 전부 authenticated. 미인증 `/api/**` 요청은 302 대신 401 JSON (`{"error":"로그인이 필요합니다"}`), 그 외는 `/login`으로 리다이렉트.
  - formLogin: loginPage `/login`, 성공 시 `/`, 실패 시 `/login?error`. logout: POST `/logout` → `/login?logout`.
  - PasswordEncoder: BCrypt 빈.
  - remember-me는 사용하지 않음. 세션 타임아웃은 application.yml에서 7일로 설정됨.
- `auth/WorkerKeyFilter.java` (OncePerRequestFilter, `/api/worker/` 경로에만 동작)
- `auth/AppUserDetailsService.java` (UserDetailsService, `AppUserDetails` 반환)
- `auth/AuthService.java` signup(username, password, displayName): 검증(아이디 4~30자 영숫자_, 비번 8자 이상), 중복 시 ApiException 409, `app.signup-enabled=false`면 403
- `auth/AuthController.java` (@Controller): GET `/login` → `login`, GET `/signup` → `signup`(가입 비활성이면 `/login`으로 리다이렉트), POST `/signup` (form: username, password, passwordConfirm, displayName) → 성공 `redirect:/login?signup`, 실패 시 같은 화면에 `error` 모델
- `auth/HomeController.java` GET `/` → `app` 템플릿 (모델 `displayName`)
- `templates/login.html`, `templates/signup.html` (Thymeleaf, `/css/app.css` 사용, 한국어 UI)

### B. 페이지·이미지·검색 (`page`, `upload`, `search`)
엔티티: `page/Page.java`, `upload/UploadFile.java`, 리포지토리, 서비스, 컨트롤러.

| 메서드 | URL | 요청 | 응답 |
|---|---|---|---|
| GET | `/api/pages/tree` | | `[{id, parentId, title, sortOrder}]` (내 전체 페이지, sortOrder→id 순) |
| GET | `/api/pages/{id}` | | `PageDetail` |
| POST | `/api/pages` | `{parentId: Long?, title: String?}` | `PageDetail` (title 비면 "제목 없음", sortOrder = 형제 최대+1) |
| PUT | `/api/pages/{id}` | `{title, content}` | `PageDetail` (title 1~200자, content 최대 2,000,000자) |
| PATCH | `/api/pages/{id}/move` | `{parentId: Long?, sortOrder: int}` | `PageDetail` (자기 자신·자손 밑으로 이동 금지 → 400) |
| DELETE | `/api/pages/{id}` | | 204. 자손 페이지 전부 삭제(재귀), 해당 페이지들에 연결된 recording.page_id는 NULL로 (native update `UPDATE recording SET page_id = NULL WHERE page_id IN (...)`) |
| POST | `/api/uploads/images` | multipart `file` | `{url: "/files/{id}"}` (png/jpg/jpeg/gif/webp만, 10MB 이하, 확장자는 content-type 기준) |
| GET | `/files/{id}` | | 이미지 바이트, 소유자만, `Content-Type` 원본, `Cache-Control: private, max-age=86400` |
| GET | `/api/search?q=` | q 2자 이상 | `[{kind: "PAGE"|"RECORDING", id, pageId, title, snippet}]` 최대 50건 |

`PageDetail` = `{id, parentId, title, content, createdAt, updatedAt, breadcrumbs: [{id, title}] (루트→부모 순, 자기 제외), children: [{id, title}]}`

검색: MySQL `MATCH(...) AGAINST(? IN BOOLEAN MODE)` native query. 검색어는 공백으로 나눠 각 토큰 앞에 `+` 붙이고, 불린 연산자 문자(`+-<>()~*"@`)는 제거. 페이지(title, content)와 recording(title, transcript, summary) 둘 다 검색, user_id 필터. snippet은 검색어 첫 등장 위치 앞뒤 60자 (없으면 앞 120자), 마크다운 이미지 문법 제거. recording 결과의 pageId는 recording.page_id.

### C. 녹음·작업 큐·워커 API (`recording`, `job`, `worker`)
엔티티: `recording/Recording.java`, `recording/RecordingChunk.java`, `job/Job.java`, 리포지토리, 서비스, 컨트롤러, 스케줄러.

사용자 API:

| 메서드 | URL | 요청 | 응답 |
|---|---|---|---|
| POST | `/api/recordings` | `{pageId: Long?, mode: "MIC"|"ZOOM", language: "ko"|"ja"|"en"|null, title: String?}` | `RecordingDetail` (pageId 있으면 내 페이지인지 검사 — native/JPQL로 `page` 테이블 조회, B의 클래스 import 금지. title 비면 `"2026-11-19 14:08 수업 녹음"`) |
| POST | `/api/recordings/{id}/chunks` | multipart `file`, `seq`(int ≥0), `offsetMs`(long) | `{chunkId, seq}`. status RECORDING 또는 ENDED(종료 후 늦게 도착한 조각)일 때만. seq ≥ maxHours*60/chunkMinutes+2면 400. 같은 seq 이미 있으면 기존 것 그대로 200 (멱등). 저장 시 확장자 webm(content-type `audio/webm`) / ogg / m4a(audio/mp4). 25MB 이하. chunk + TRANSCRIBE job 같은 트랜잭션에서 생성. `last_chunk_at` 갱신 |
| POST | `/api/recordings/{id}/end` | `{lastSeq: int}` | `RecordingDetail`. RECORDING일 때만 → ENDED, ended_at, expected_chunks = lastSeq+1 (lastSeq = -1이면 0). 이후 fan-in 검사 |
| GET | `/api/recordings/{id}` | | `RecordingDetail` |
| GET | `/api/recordings?pageId=` | pageId 생략 시 전체 | `[RecordingSummary]` 최신순 |
| PATCH | `/api/recordings/{id}` | `{title?, pageId?}` (pageId -1 = 연결 해제) | `RecordingDetail` |
| DELETE | `/api/recordings/{id}` | | 204. 남은 음성 파일 삭제, 관련 job 삭제, chunk 삭제 |
| POST | `/api/recordings/{id}/retry-summary` | | FAILED 또는 DONE일 때 SUMMARIZE job 재등록, status SUMMARIZING |

`RecordingDetail` = `{id, pageId, title, mode, language, status, startedAt, endedAt, maxEndAt, chunkTotal, chunkDone, chunkFailed, expectedChunks, transcript, summary, error}`
(`maxEndAt` = startedAt + maxHours, `chunkTotal` = 받은 chunk 수)
`RecordingSummary` = `{id, pageId, title, mode, status, startedAt, endedAt, chunkTotal, chunkDone}`

워커 API (`X-Worker-Key` 인증, A의 필터가 처리):

| 메서드 | URL | 요청 | 응답 |
|---|---|---|---|
| POST | `/api/worker/claim` | `{workerId: String}` | 일 없으면 204. 있으면 `{jobId, type, refId, attempt, payload}` |
| GET | `/api/worker/chunks/{chunkId}/audio` | | 음성 바이트 (`application/octet-stream`, 헤더 `X-Audio-Ext: webm`) |
| POST | `/api/worker/jobs/{jobId}/heartbeat` | `{workerId}` | 204 (locked_at = now). 내 job 아니면 409 |
| POST | `/api/worker/jobs/{jobId}/complete` | `{workerId, text?, detectedLanguage?, summary?}` | 204. RUNNING && locked_by == workerId 아니면 409 |
| POST | `/api/worker/jobs/{jobId}/fail` | `{workerId, error, retryable: boolean}` | 204. 같은 409 규칙 |

`payload`:
- TRANSCRIBE: `{chunkId, recordingId, seq, offsetMs, language (null=자동), audioUrl: "/api/worker/chunks/{chunkId}/audio"}`
- SUMMARIZE: `{recordingId, title, chunks: [{seq, offsetMs, text}]}` (seq 오름차순, 실패 구간은 text = `"[이 구간 받아쓰기 실패]"`)

claim 규칙 (JobService, `@Transactional`, native query):
```sql
SELECT * FROM job
WHERE status = 'PENDING'
   OR (status = 'RUNNING' AND locked_at < :leaseCutoff)
ORDER BY priority DESC, created_at ASC, id ASC
LIMIT 1
FOR UPDATE SKIP LOCKED
```
- 뽑힌 job의 attempts ≥ maxAttempts면 → FAILED 처리(error "재시도 한도 초과") + 대상 실패 처리(아래) 후 다음 후보를 다시 찾음 (반복, 최대 20번).
- 아니면 RUNNING, locked_by, locked_at=now, attempts+1.
- payload를 만드는 중 대상(chunk/recording)이 삭제됐으면 job DONE 처리 후 다음 후보.

완료/실패 처리:
- TRANSCRIBE complete: chunk.text, detected_language, status DONE, 음성 파일 deleteQuietly + audio_path NULL. job DONE. → fan-in 검사.
- SUMMARIZE complete: recording.summary, status DONE, job DONE.
- fail retryable && attempts < maxAttempts → job PENDING, locked_by/locked_at NULL, error 기록. 아니면 job FAILED + 대상 실패 처리.
- 대상 실패 처리: TRANSCRIBE → chunk FAILED, 음성 파일은 남겨둠(수동 재시도 대비 X → 삭제), fan-in 검사. SUMMARIZE → recording FAILED, error.

fan-in 검사 (`RecordingService.checkReadyForSummary(recordingId)`, recording 행 `SELECT ... FOR UPDATE`로 잠그고):
- status == ENDED && expected_chunks != null && (DONE + FAILED chunk 수) ≥ expected_chunks && PENDING chunk 0개 → transcript 조립 + status SUMMARIZING + SUMMARIZE job 생성.
- transcript 조립: seq 순서로 `"[HH:MM:SS]\n" + text + "\n\n"` (offsetMs 기준, 실패는 `[이 구간 받아쓰기 실패]`). chunk 0개면 transcript "", summary "(녹음된 내용 없음)", status DONE, job 생성 안 함.
- 호출 지점: TRANSCRIBE 완료/최종실패 직후, `/end` 직후, 스케줄러.

스케줄러 (`recording/RecordingScheduler`, 1분마다 `@Scheduled(fixedDelay = 60000)`):
- RECORDING인데 started_at + maxHours + 10분 지남 → 강제 ENDED (expected_chunks = 받은 chunk 수 기준 max(seq)+1, 없으면 0), fan-in 검사
- RECORDING인데 last_chunk_at(없으면 started_at)이 staleMinutes 지남 → 같은 처리 (탭 닫힘 대비)
- ENDED인데 ended_at + 30분 지났고 expected_chunks보다 chunk가 적음(늦은 조각 영영 안 옴) → expected_chunks = 실제 chunk 수로 낮추고 fan-in 검사

### D. 프론트엔드 (`templates/app.html`, `static/**`)
- `templates/app.html` 하나로 SPA. 해시 라우팅: `#/pages/{id}`, `#/search?q=`, `#/recordings/{id}`, 기본은 첫 페이지 또는 빈 화면 안내.
- 레이아웃: 왼쪽 사이드바(페이지 트리 — 접기/펼치기, 하위 페이지 추가 버튼, 드래그 없이 "이동" 버튼으로 부모 선택), 상단 검색창, 오른쪽 본문.
- 본문(페이지): 제목 input, Toast UI Editor 3.2.2 (`https://uicdn.toast.com/editor/3.2.2/toastui-editor-all.min.js`, CSS `https://uicdn.toast.com/editor/3.2.2/toastui-editor.min.css`), 마크다운 모드 기본. 이미지 붙여넣기/드래그 시 `addImageBlobHook`으로 `/api/uploads/images` 업로드. 자동 저장(입력 멈추고 1.5초 후 PUT) + 저장 상태 표시. 브레드크럼, 하위 페이지 목록. "페이지 링크 넣기" 버튼: 내 페이지 검색 팝업 → `[제목](#/pages/{id})` 삽입. 에디터 미리보기·뷰어에서 `#/pages/` 링크 클릭 시 SPA 이동, 외부 링크는 새 탭.
- 페이지 하단 "녹음" 섹션: 이 페이지의 녹음 목록, 각 녹음 상태 배지, 펼치면 요약/받아쓰기(받아쓰기는 접힌 상태), 진행 중이면 10초마다 폴링. "녹음 시작" 버튼.
- 녹음기 (`static/js/recorder.js`):
  - 모드 선택: MIC(`getUserMedia({audio:{echoCancellation:false,noiseSuppression:false,autoGainControl:true}})`) / ZOOM(`getDisplayMedia({video:true, audio:{suppressLocalAudioPlayback:false}, systemAudio:"include"})`로 시스템 소리 + 마이크를 `AudioContext.createMediaStreamDestination()`으로 믹스, 비디오 트랙은 stop). 시스템 오디오 트랙이 없으면 "화면 공유 창에서 '시스템 오디오 공유'를 체크하세요" 경고 후 중단.
  - 언어 선택(자동/ko/ja/en). 제목 입력(선택).
  - `MediaRecorder` mimeType `audio/webm;codecs=opus` (미지원 시 `audio/webm`, 그것도 없으면 `audio/mp4`). **조각마다 MediaRecorder를 stop → 새로 start** 해서 각 조각이 독립 재생 가능한 파일이 되게. 조각 길이 = 5분, `audioBitsPerSecond: 32000`.
  - 조각 업로드 큐: 실패 시 지수 백오프 재시도(최대 10분 간격, 무한), 업로드 대기 수 표시. `beforeunload` 경고. 업로드 대기분은 IndexedDB(`studynote-recorder` DB)에 저장해서 새로고침해도 다시 올림.
  - 경과 시간, 남은 시간(9시간 기준) 표시, 9시간 되면 자동 종료. 종료 시 마지막 조각 업로드 → `/end`에 `lastSeq` 보냄(업로드 성공 여부와 무관하게 마지막으로 만든 seq).
  - `navigator.wakeLock.request('screen')` 시도 (실패 무시).
  - 녹음은 페이지를 이동해도 끊기지 않게 녹음기 상태는 전역(사이드바 하단 미니 표시줄).
- `#/recordings/{id}`: 녹음 상세(요약, 받아쓰기 전문, 페이지 연결 변경, 제목 수정, 요약 재시도, 삭제).
- 검색 결과 화면: 종류 배지, 제목, snippet(검색어 `<mark>`), 클릭 시 이동.
- `static/js/api.js`: fetch 래퍼 (CSRF 헤더, JSON, 401이면 `/login`으로 이동, `{error}` 메시지 throw).
- 파일: `static/css/app.css`, `static/js/api.js`, `static/js/app.js`(라우터·초기화), `static/js/tree.js`, `static/js/page.js`, `static/js/recorder.js`, `static/js/recordings.js`, `static/js/search.js`. ES 모듈(`<script type="module">`), 빌드 도구 없음. 라이트/다크 둘 다(`prefers-color-scheme`). 모바일 폭에서도 깨지지 않게(사이드바 토글).
- XSS: 서버에서 온 문자열은 textContent로 넣기. 검색 snippet 하이라이트도 escape 후 `<mark>`.

### E. Python 워커 (`worker/`)
- `worker/worker.py`, `worker/requirements.txt`, `worker/.env.example`, `worker/README.md`(한국어), `worker/run_worker.bat`(윈도우), `worker/run_worker.sh`(우분투)
- 설정(.env, python-dotenv): `SERVER_URL`, `WORKER_KEY`, `WORKER_ID`(기본 hostname), `POLL_INTERVAL`(5), `WHISPER_MODEL`(large-v3), `WHISPER_DEVICE`(cuda), `WHISPER_COMPUTE_TYPE`(int8_float16), `OLLAMA_URL`(http://localhost:11434), `OLLAMA_MODEL`(qwen2.5:7b-instruct), `SUMMARY_GROUP_CHUNKS`(6), `TMP_DIR`
- 루프: claim → 204면 sleep → TRANSCRIBE/SUMMARIZE 처리 → complete/fail. 한 번에 job 하나. 처리 중 60초마다 heartbeat 스레드. 서버 연결 실패 시 백오프 후 계속(죽지 않음). Ctrl+C로 깔끔하게 종료.
- TRANSCRIBE: 음성 다운로드(임시파일, 끝나면 삭제) → faster-whisper `WhisperModel` 지연 로딩 → `transcribe(path, language=payload.language, vad_filter=True, beam_size=5, multilingual=(language is None), condition_on_previous_text=False)` → 세그먼트 텍스트를 줄바꿈으로 연결. 빈 결과면 text "". detectedLanguage = info.language. 다운로드 404 등 영구 오류는 retryable=false, 그 외는 true.
- GPU 메모리(8GB): SUMMARIZE 직전에 whisper 모델 해제(`del` + `gc.collect()`), Ollama 호출은 `keep_alive: 0`.
- SUMMARIZE (계층 요약): chunks를 `SUMMARY_GROUP_CHUNKS`개씩 묶어 부분 요약(구간 시작 시각 표기) → 부분 요약들을 합쳐 최종 요약. 묶음이 1개면 부분 요약 = 최종. 모든 출력은 한국어 마크다운. 최종 형식: `## 한 줄 요약`, `## 핵심 내용`(불릿), `## 시간대별 정리`(`- [HH:MM:SS] 내용`), `## 용어·키워드`, `## 복습 질문`(3~5개). 수업 원문에 일본어·영어 용어가 있으면 원어 병기. 텍스트가 모두 비었으면 Ollama 호출 없이 "(받아쓴 내용 없음)".
- Ollama `/api/chat`, `stream: false`, `options: {num_ctx: 16384, temperature: 0.3}`, 타임아웃 600초.
- 로깅: 표준 logging, 시간 포함.
