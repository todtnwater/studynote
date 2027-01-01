**한국어** | [日本語](README.ja.md)

# StudyNote

하루 9시간 수업을 녹음하면, 집에 있는 GPU 노트북이 받아쓰고 요약해서 노트에 붙여 주는 학습 노트 사이트입니다.
노션으로 수업을 정리하다가 긴 녹음을 다루기 불편해서 직접 만들었고, 지금 동료들과 함께 쓰고 있습니다.

- **외부 AI 서비스로 음성을 보내지 않습니다.** 받아쓰기, 요약, 번역 모두 집에 있는 장비에서 처리합니다.
- **받아쓰기가 끝난 음성 파일은 지웁니다.** 글자만 남습니다.

## 주요 기능

| 기능 | 내용 |
|---|---|
| 긴 녹음 | 브라우저에서 최대 9시간 연속 녹음. 마이크, 또는 화면 공유 소리 + 마이크(줌 수업) |
| 실시간 자막 | 녹음 중에 한국어·일본어·영어를 자동으로 구분해 자막 표시, 자막 번역 |
| 받아쓰기·요약 | 녹음이 끝나면 주제별 정리 노트를 만들어 페이지에 첨부 |
| 노트 | 하위 페이지 구조, WYSIWYG 편집, 이미지·파일 첨부, 노션 내보내기(zip) 가져오기 |
| 검색 | 페이지, 받아쓰기, 요약을 한 번에 검색 (한국어·일본어 지원) |
| 공유 | 로그인 없이 읽는 공개 링크, 팀원 초대(읽기/편집) |
| 관리 | 가입 승인, 사용자별 녹음 허용, 작업 현황 화면 |

## 구조

```mermaid
flowchart LR
    B[브라우저] -->|5분 조각 업로드| S[Spring Boot 서버]
    S --- D[(MySQL 8)]
    W[Python 워커<br/>받아쓰기 CPU · 요약 GPU] -->|작업 요청| S
    S -->|음성 조각| W
    W -->|받아쓰기·요약 결과| S
    B -.->|녹음 중 소리| S
    S -.->|소리 전달| L[실시간 자막 서버<br/>CPU]
    L -.->|자막·번역| S
```

실선은 저장되는 받아쓰기, 점선은 녹음 중에 보여 주는 실시간 자막입니다.
워커가 서버에 작업을 가지러 오는 방식이라, 받아쓰기 워커 쪽에는 열어 둘 포트가 없습니다.

## 만들면서 해결한 것

**워커가 일하다 꺼지면?**
작업을 가져갈 때 `FOR UPDATE SKIP LOCKED`로 잠가서 두 워커가 같은 작업을 집지 않습니다. 워커는 60초마다 살아 있다고 알리고, 15분 동안 소식이 없으면 서버가 그 작업을 다시 내줍니다.

**8GB GPU 한 대로 받아쓰기와 요약을 같이 하려면?**
처음에는 Whisper(받아쓰기)와 LLM(요약)이 GPU를 나눠 쓰다가 메모리 부족으로 작업이 실패했습니다. 그래서 받아쓰기를 CPU에서 도는 TinyASR로 옮기고, GPU는 요약에만 쓰도록 나눴습니다. 잠깐 생긴 오류로 재시도 횟수를 다 써 버리지 않게, 실패할수록 1분, 4분으로 간격도 늘립니다(최대 3번).

**5분 경계에서 말이 잘리면?**
조각을 10초씩 겹쳐 녹음하고, 겹친 부분은 한쪽만 남깁니다. 정식 받아쓰기에서 빠진 문장은 실시간 자막과 비교해 채웁니다.

**LLM이 없는 내용을 지어내면?**
받아쓴 글이 300자보다 짧으면 요약하지 않고, 요약한 뒤에는 원문과 대조하는 검증 단계를 거칩니다.

**인터넷이 끊기면?**
올리지 못한 조각은 브라우저에 저장했다가 다시 올립니다.

2027년 1월 1일 기준으로 음성 조각 2,677개를 처리했고, 최종 실패는 8개(약 0.3%)입니다. 모두 받아쓰기를 GPU로 하던 때의 메모리 부족이 원인이었습니다.

## 사용 기술

| 부분 | 기술 |
|---|---|
| 서버 | Java 17, Spring Boot 3.3, Spring Security, JPA, Thymeleaf |
| DB | MySQL 8 (ngram 전문 검색) |
| 화면 | 바닐라 JavaScript, Toast UI Editor |
| 받아쓰기 | [TinyASR](https://github.com/dkaraush/tinyasr) (CPU) |
| 번역 | [TinyTranslate](https://github.com/dkaraush/tinytranslate) (CPU) |
| 요약 | 로컬 LLM (GPU). OpenAI 호환 서버 또는 Ollama |
| 운영 | Ubuntu, systemd, Cloudflare Tunnel, Tailscale |

## 설치

필요한 것: JDK 17 이상, Maven 3.9 이상, MySQL 8.0 이상. 받아쓰기와 요약에는 Python 워커를 돌릴 컴퓨터가 따로 필요합니다.

### 1. DB 만들기

```sql
CREATE DATABASE study_notes DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'studynote'@'localhost' IDENTIFIED BY '여기에_비밀번호';
GRANT ALL PRIVILEGES ON study_notes.* TO 'studynote'@'localhost';
```

테이블은 서버가 처음 뜰 때 자동으로 만들어집니다.

### 2. 빌드와 실행

```bash
bash scripts/fetch-vendor.sh      # 에디터 파일 내려받기 (처음 한 번)
mvn -DskipTests package
openssl rand -hex 32              # 워커 키 만들기

STUDYNOTE_WORKER_KEY=위에서_만든_키 DB_PASSWORD=여기에_비밀번호 \
  java -jar target/studynote-0.1.0.jar
```

`http://localhost:8090`에서 회원가입하면 **첫 계정이 관리자**가 됩니다. 누구나 첫 계정을 만들 수 있으니, 인터넷에 공개하기 전에 먼저 가입하세요. 그다음 가입자는 관리자가 승인해야 로그인할 수 있습니다.

### 3. 환경 변수

| 변수 | 기본값 | 설명 |
|---|---|---|
| `PORT` | 8090 | 서버 포트 |
| `DB_HOST` / `DB_PORT` / `DB_NAME` | localhost / 3306 / study_notes | DB 위치 |
| `DB_USER` / `DB_PASSWORD` | studynote / studynote | DB 계정 |
| `STUDYNOTE_STORAGE` | ./data | 이미지와 녹음 조각 저장 폴더 |
| `STUDYNOTE_WORKER_KEY` | (없음) | 워커 인증 키. 비어 있으면 워커가 접속할 수 없음 |
| `STUDYNOTE_SIGNUP` | true | 회원가입 허용 여부 |
| `STUDYNOTE_LIVE_URL` | (없음) | 실시간 자막 서버 주소. 비어 있으면 자막과 번역이 꺼짐 |

### 4. 워커

`worker/.env.example`을 `.env`로 복사해서 서버 주소와 워커 키를 넣고 실행합니다.

```bash
cd worker
cp .env.example .env
./run_worker.sh --self-test       # 점검
./run_worker.sh                   # 실행
```

자세한 설치 방법은 [worker/README.md](worker/README.md)에 있습니다.

기본 설정은 TinyASR로 받아쓰기 때문에 `~/tinyasr`에 TinyASR을 빌드해 두어야 합니다. TinyASR 대신 faster-whisper를 GPU로 쓰려면 `.env`에 `TINYASR_ENABLED=0`을 넣으세요.

실시간 자막을 쓰려면 TinyASR을 준비한 뒤 `worker/live_server.py`를 실행하고, 그 주소를 서버의 `STUDYNOTE_LIVE_URL`에 넣습니다. 번역까지 쓰려면 `~/tinytranslate`에 TinyTranslate도 필요합니다.

### 5. 인터넷에 공개할 때

- 브라우저 녹음은 HTTPS에서만 동작합니다(`localhost`는 예외). Cloudflare Tunnel 같은 HTTPS 주소로 접속하세요.
- Cloudflare 무료 플랜은 요청 하나가 100MB까지입니다. 녹음 조각은 최대 25MB라 괜찮지만, 큰 노션 zip은 집 안에서 서버 주소로 직접 올리세요.

## 줌 수업 녹음

녹음 방식에서 **화면 소리 + 마이크**를 고릅니다. PC용 크롬이나 엣지가 필요합니다.

- **줌을 브라우저에서 열 때 (윈도우, 맥, 리눅스)**: 화면 공유 창에서 줌이 열린 **탭**을 고르고 **탭 오디오 공유**를 켭니다.
- **줌 앱을 쓸 때 (윈도우)**: **전체 화면**을 고르고 **시스템 오디오 공유**를 켭니다.

녹음하기 전에 강사와 참가자에게 동의를 받으세요.
