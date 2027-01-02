# StudyNote 워커 (받아쓰기·요약·실시간 자막)

StudyNote 서버(Spring Boot)에서 작업을 받아 처리하는 Python 프로그램입니다. 우분투 24.04에서 사용하고 있으며, 받아쓰기에 리눅스용 라이브러리(`.so`)를 쓰기 때문에 리눅스가 필요합니다.

| 하는 일 | 도구 | 장치 |
|---|---|---|
| 받아쓰기 | [TinyASR](https://github.com/dkaraush/tinyasr) | CPU |
| 실시간 자막 | TinyASR | CPU |
| 자막 번역 | [TinyTranslate](https://github.com/dkaraush/tinytranslate) | CPU |
| 요약 | 로컬 LLM (llama-server 또는 Ollama) | GPU |

받아쓰기를 CPU로 하기 때문에 GPU는 요약 LLM이 혼자 씁니다.

## 파일

| 파일 | 내용 |
|---|---|
| `worker.py` | 워커 본체. 작업을 받아 받아쓰기와 요약을 처리 |
| `tinyasr_engine.py` | 한국어·일본어·영어를 구간마다 판별해 받아쓰기 |
| `caption_merge.py` | 실시간 자막과 비교해 받아쓰기에서 빠진 문장을 채움 |
| `term_fix.py` | 요약 전에 잘못 적힌 전문 용어를 고침 |
| `live_server.py` | 실시간 자막 서버 (따로 실행) |
| `translate_engine.py` | 자막 번역 |
| `run_worker.sh` | 가상환경 생성, 패키지 설치, 워커 실행 |

## 동작

1. 서버에 작업을 요청합니다. 없으면 5초 쉬고 다시 요청합니다.
2. 처리하는 동안 60초마다 서버에 알립니다. 15분 동안 소식이 없으면 서버가 작업을 다시 내줍니다.
3. 받아쓰기는 소리를 최대 8초씩 나눠 언어를 판별하고, 언어에 맞는 모델로 처리합니다. 한 녹음에 여러 언어가 섞여도 됩니다.
4. 녹음이 끝나면 전체 내용을 개요, 액션 아이템, 주제별 정리로 요약하고 원문과 대조합니다.
5. 서버 연결이 끊기면 간격을 최대 60초까지 늘리며 계속 다시 시도합니다.

워커가 서버로 접속하는 방식이라 `worker.py`에는 열어 둘 포트가 없습니다. 실시간 자막 서버만 포트(기본 8093)를 사용합니다.

## 설치

### 1. 기본 도구

```bash
sudo apt update
sudo apt install -y git curl build-essential python3 python3-venv
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal
source "$HOME/.cargo/env"
```

Rust는 1.85 이상이 필요합니다.

### 2. TinyASR

```bash
git clone --filter=blob:none --no-checkout https://github.com/dkaraush/tinyasr.git ~/tinyasr
cd ~/tinyasr
git sparse-checkout set --no-cone '/*' '!/web/' '!/models/' \
  '/models/ko.tzf.gz' '/models/ja.tzf.gz' '/models/en-ru-uk.tzf.gz' \
  '/models/silero_vad.onnx.gz' '/models/tinylid.bin.gz'
git checkout caecfc07cc1ebc5cc13337642ae7641c56455a6d
cargo rustc --release --features c-api --lib --crate-type cdylib
gunzip -k models/*.gz
```

### 3. TinyTranslate (자막 번역을 쓸 때만)

```bash
git clone --filter=blob:none --no-checkout https://github.com/dkaraush/tinytranslate.git ~/tinytranslate
cd ~/tinytranslate
git sparse-checkout set --no-cone '/*' '!/web/' '!/models/' \
  '/models/core.ttpack.gz' \
  '/models/ko.ttpack.gz' '/models/ko_in.ttpack.gz' '/models/ko_out.ttpack.gz' \
  '/models/ja.ttpack.gz' '/models/ja_in.ttpack.gz' '/models/ja_out.ttpack.gz' \
  '/models/en.ttpack.gz' '/models/en_in.ttpack.gz' '/models/en_out.ttpack.gz'
git checkout 7a5531ca12c0712394664dd7dc9f94d888c9a6c5
cargo rustc --release --features c-api --lib --crate-type cdylib
gunzip -k models/*.gz
```

### 4. 요약 LLM

둘 중 하나를 준비하고 `.env`에 적습니다.

- **OpenAI 호환 서버** (llama.cpp의 llama-server 등): 긴 내용을 한 번에 요약합니다.

  ```
  LLM_BACKEND=openai
  LLM_URL=http://127.0.0.1:8081
  LLM_MODEL=모델_이름
  ```

- **Ollama**: 녹음을 나눠 요약한 뒤 합칩니다.

  ```
  LLM_BACKEND=ollama
  OLLAMA_URL=http://localhost:11434
  OLLAMA_MODEL=exaone3.5:7.8b
  ```

### 5. 설정과 실행

```bash
cd ~/studynote/worker
cp .env.example .env
nano .env                 # SERVER_URL, WORKER_KEY, 요약 LLM
./run_worker.sh
```

처음 실행하면 가상환경을 만들고 패키지를 설치합니다. 로그에 `TinyASR로 받아씀`이 나오면 받아쓰기가 정상입니다. `Ctrl+C`를 한 번 누르면 하던 작업을 마치고 종료합니다.

## 설정 (`.env`)

| 키 | 기본값 | 설명 |
|---|---|---|
| `SERVER_URL` | http://localhost:8090 | StudyNote 서버 주소 (끝에 `/` 없이) |
| `WORKER_KEY` | (필수) | 서버의 `STUDYNOTE_WORKER_KEY`와 같은 값 |
| `WORKER_ID` | 컴퓨터 이름 | 작업 현황에 표시되는 이름 |
| `POLL_INTERVAL` | 5 | 작업이 없을 때 다시 묻는 간격(초) |
| `TINYASR_DIR` | ~/tinyasr | TinyASR 위치 |
| `TINYASR_THREADS` | 4 | 받아쓰기에 쓸 CPU 스레드 수 |
| `WHISPER_HOTWORDS` | (없음) | 수업에 자주 나오는 용어를 쉼표로 구분. 이름은 예전 것이지만 TinyASR과 용어 교정에도 사용 |
| `TERM_FIX` | 1 | 전문 용어 교정. 0이면 끔 |
| `TERM_FIX_URL` / `TERM_FIX_MODEL` | http://127.0.0.1:8081 / qwen4 | 용어 교정에 쓸 OpenAI 호환 서버. 연결되지 않으면 교정만 건너뜀 |
| `CAPTION_MERGE` | 1 | 실시간 자막으로 빠진 문장 채우기. 0이면 끔 |
| `LLM_BACKEND` | ollama | `openai` 또는 `ollama` |
| `SUMMARY_MIN_CHARS` | 300 | 받아쓴 글이 이보다 짧으면 요약하지 않음 |
| `SUMMARY_VERIFY` | 1 | 요약을 원문과 대조. 0이면 끔 |
| `LIVE_HOST` / `LIVE_PORT` | 127.0.0.1 / 8093 | 실시간 자막 서버 주소 |
| `LIVE_MAX_SESSIONS` | 3 | 동시에 자막을 쓸 수 있는 녹음 수 |
| `TINYTRANSLATE_DIR` | ~/tinytranslate | TinyTranslate 위치 |

## 실시간 자막 서버

StudyNote 서버와 다른 컴퓨터에서 돌린다면 `.env`의 `LIVE_HOST`에 그 컴퓨터의 내부망 또는 Tailscale 주소를 넣습니다. 인터넷에 직접 공개하지 마세요.

```bash
cd ~/studynote/worker
.venv/bin/python live_server.py
curl http://127.0.0.1:8093/health      # 다른 터미널에서. LIVE_HOST를 바꿨다면 그 주소로
```

그다음 StudyNote 서버의 환경 변수 `STUDYNOTE_LIVE_URL`에 `http://주소:8093`을 넣고 서버를 재시작합니다.

## 자동 실행 (systemd)

`/etc/systemd/system/studynote-worker.service`를 만듭니다. `사용자`는 실제 계정 이름으로 바꿉니다.

```ini
[Unit]
Description=StudyNote worker
After=network-online.target
Wants=network-online.target

[Service]
User=사용자
WorkingDirectory=/home/사용자/studynote/worker
ExecStart=/home/사용자/studynote/worker/run_worker.sh
Restart=on-failure
RestartSec=30
KillSignal=SIGINT
TimeoutStopSec=900

[Install]
WantedBy=multi-user.target
```

실시간 자막 서버는 `/etc/systemd/system/studynote-live.service`로 따로 만듭니다.

```ini
[Unit]
Description=StudyNote live caption server
After=network-online.target
Wants=network-online.target

[Service]
User=사용자
WorkingDirectory=/home/사용자/studynote/worker
ExecStart=/home/사용자/studynote/worker/.venv/bin/python live_server.py
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now studynote-worker studynote-live
journalctl -u studynote-worker -f
```

## 문제 해결

| 증상 | 확인할 것 |
|---|---|
| `워커 인증 실패(401)` | `WORKER_KEY`가 서버의 `STUDYNOTE_WORKER_KEY`와 같은지 |
| `서버 연결 실패`가 계속됨 | `SERVER_URL`, 방화벽, 서버 포트 |
| `TinyASR 실패` | `~/tinyasr/target/release/libtinyasr.so`와 `models/`에 압축을 푼 모델이 있는지 |
| 요약이 실패함 | LLM 서버가 켜져 있는지, `.env`의 주소와 모델 이름이 맞는지 |
| 자막이 안 나옴 | `STUDYNOTE_LIVE_URL`, `/health` 응답, 동시에 쓰는 녹음 수 |
| 자막은 나오는데 번역이 안 됨 | `~/tinytranslate` 빌드와 모델 |
