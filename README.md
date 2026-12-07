# StudyNote

수업 녹음 → 받아쓰기 → 요약 → 노션식 페이지 정리. 개인용(비공개) 사이트.

```
[브라우저] ──5분 조각 업로드──▶ [홈서버: Spring Boot + MySQL 8]
                                      ▲  │
                         작업 가져가기 │  │ 받아쓰기·요약 결과
                                      │  ▼
                              [오멘16: Python 워커]
                              faster-whisper + Ollama
```

- 서버(`/`): 이 Maven 프로젝트. GPU 필요 없음.
- 워커(`worker/`): 오멘16에서 실행. 설치법은 `worker/README.md`.
- 설계 기준 문서: `CONTRACT.md`

## 1. MySQL 준비

MySQL 8.0 이상 필요 (`FOR UPDATE SKIP LOCKED`, ngram 파서).

```sql
CREATE DATABASE IF NOT EXISTS study_notes DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'studynote'@'localhost' IDENTIFIED BY '여기에_비밀번호';
GRANT ALL PRIVILEGES ON study_notes.* TO 'studynote'@'localhost';
FLUSH PRIVILEGES;
```

테이블은 서버가 처음 뜰 때 `schema.sql`로 자동 생성됨 (`CREATE TABLE IF NOT EXISTS`).

한국어·일본어 검색은 ngram 토큰 크기 2가 기본값이라 따로 설정 안 해도 됨. 확인:

```sql
SHOW VARIABLES LIKE 'ngram_token_size';
```

## 2. 환경 변수

| 변수 | 기본값 | 설명 |
|---|---|---|
| `PORT` | 8090 | 서버 포트 |
| `DB_HOST` / `DB_PORT` / `DB_NAME` | localhost / 3306 / study_notes | |
| `DB_USER` / `DB_PASSWORD` | studynote / studynote | |
| `STUDYNOTE_STORAGE` | ./data | 이미지·녹음 조각 저장 폴더 |
| `STUDYNOTE_WORKER_KEY` | (없음) | 워커 인증 키. **비어 있으면 워커가 접속 못 함** |
| `STUDYNOTE_SIGNUP` | false | 가입 허용 여부. 계정이 하나도 없을 땐 이 값과 상관없이 첫 가입은 됨 |

워커 키 만들기 (리눅스):

```bash
openssl rand -hex 32
```

## 3. 빌드·실행

JDK 17 이상, Maven 3.9 이상 필요.

```bash
mvn -DskipTests package
STUDYNOTE_WORKER_KEY=위에서만든키 DB_PASSWORD=비밀번호 java -jar target/studynote-0.1.0.jar
```

`http://서버IP:8090` 접속 → 회원가입(첫 계정) → 로그인. 첫 계정이 생기면 자동으로 가입이 막힘.

**주의:** 계정이 0개인 동안은 누구나 첫 가입이 가능하니까, Cloudflare 터널에 연결하기 전에 집 안에서 먼저 내 계정을 만들 것.

### systemd 서비스 예시 (`/etc/systemd/system/studynote.service`)

```ini
[Unit]
Description=StudyNote
After=network.target mysql.service

[Service]
User=ssk
WorkingDirectory=/home/ssk/studynote
Environment=STUDYNOTE_WORKER_KEY=위에서만든키
Environment=DB_PASSWORD=비밀번호
Environment=STUDYNOTE_STORAGE=/home/ssk/studynote/data
Environment=STUDYNOTE_SIGNUP=false
ExecStart=/usr/bin/java -jar /home/ssk/studynote/studynote-0.1.0.jar
Restart=on-failure

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now studynote
journalctl -u studynote -f
```

## 4. Cloudflare Tunnel로 열 때

- 녹음(`getUserMedia`, `getDisplayMedia`)은 **HTTPS에서만** 동작함. 집 밖에서 쓰려면 터널 도메인(https)으로 접속해야 함. 같은 PC에서 `http://localhost`는 예외로 허용됨.
- 조각 업로드가 최대 25MB라서 Cloudflare 무료 플랜 업로드 한도(100MB) 안에 들어감.
- 비공개 운영이면 Cloudflare Access(이메일 OTP)를 앞에 한 겹 더 거는 걸 추천. 단, 워커가 터널로 접속하면 `/api/worker/*` 경로는 Access에서 서비스 토큰을 쓰거나 우회 규칙을 넣어야 함. 워커는 LAN 주소(`http://192.168.x.x:8090`)로 붙는 게 제일 간단함.

## 5. 쓰는 법

1. 왼쪽 사이드바에서 페이지 만들기 → 하위 페이지는 `+`
2. 페이지 하단 **녹음 시작** → 모드 선택
   - **마이크**: 교실 수업
   - **줌**: 크롬에서 화면 공유 창이 뜨면 **전체 화면** 선택 + **시스템 오디오 공유** 체크. 줌 소리와 내 마이크가 같이 녹음됨 (윈도우 크롬/엣지 기준, 맥은 시스템 오디오 불가)
3. 녹음 중엔 탭을 닫지 말 것. 다른 페이지로 이동하는 건 괜찮음. 업로드 실패분은 브라우저에 저장됐다가 다시 올라감
4. 9시간 되면 자동 종료. 종료 후 워커가 받아쓰기 → 요약하면 페이지에 붙음
5. 상단 검색창에서 페이지·받아쓰기·요약 전체 검색

## 6. 노션 가져오기

1. 노션에서 페이지를 연 상태로 오른쪽 위 `⋯` → 내보내기
   - 내보내기 형식: Markdown & CSV / 데이터베이스 보기: 기본 보기 / 페이지 콘텐츠: 모든 콘텐츠
   - 하위 페이지 포함: 켜기 / 하위 페이지용 폴더 생성: 켜기
2. 받은 zip은 압축 풀지 말고 사이드바 **노션 가져오기**에서 업로드
   - 아무 페이지도 안 연 상태면 최상위로, 페이지를 연 상태면 그 페이지 아래로 들어감
3. 하위 페이지·이미지·첨부파일·페이지 간 링크가 그대로 옮겨짐. 이미지가 아닌 첨부(pdf, zip, html 등)는 클릭하면 다운로드됨
4. Cloudflare 터널은 요청당 100MB 제한이 있어서, 큰 zip은 집 안에서 `http://서버IP:8090`으로 올릴 것
