# StudyNote 워커 (받아쓰기·요약)

오멘16 노트북(RTX 5060 Laptop 8GB)에서 돌아가는 Python 워커입니다.
홈서버의 StudyNote(Spring Boot)에서 일을 하나씩 받아와서

- **TRANSCRIBE**: 5분짜리 녹음 조각을 faster-whisper(`large-v3`)로 받아쓰기
- **SUMMARIZE**: 녹음 전체 받아쓰기를 Ollama(`qwen2.5:7b-instruct`)로 계층 요약

을 처리하고 결과를 서버로 돌려보냅니다. 서버와는 HTTP(LAN 또는 Cloudflare Tunnel)로만 통신하고, 워커 쪽으로 들어오는 포트는 필요 없습니다.

```
worker/
├── worker.py          워커 본체 (python worker.py --self-test 로 점검)
├── requirements.txt
├── .env.example       설정 예시 → .env 로 복사
├── run_worker.bat     윈도우: .venv 생성 + 패키지 설치 + 실행
└── run_worker.sh      우분투: 같은 동작
```

---

## 1. 동작 요약

1. `POST /api/worker/claim` 으로 일을 하나 받습니다. 일이 없으면(204) `POLL_INTERVAL`초 쉬고 다시 물어봅니다.
2. 일을 처리하는 동안 60초마다 `heartbeat`를 보냅니다(서버 lease 15분 연장). 끝나면 heartbeat 스레드를 확실히 멈춥니다.
3. 결과는 `complete`, 실패는 `fail`로 보고합니다.
   - 영구 실패(`retryable: false`): 음성 404, 0바이트/손상/소리 데이터가 없는 음성
   - 재시도 가능(`retryable: true`): GPU 메모리 부족(CUDA OOM), Ollama 연결 실패, 네트워크 오류 등
   - 서버가 `409`를 주면(그 사이 다른 워커에 재배정됨) 기록만 하고 넘어갑니다.
4. 서버가 꺼져 있거나 연결이 끊기면 죽지 않고 5초 → 10초 → … 최대 60초 간격으로 계속 다시 시도합니다.
5. GPU 메모리 8GB를 나눠 쓰기 위해
   - Whisper 모델은 첫 TRANSCRIBE 때 로딩(지연 로딩)하고,
   - SUMMARIZE 직전에 Whisper 모델을 해제하고,
   - Ollama는 `keep_alive: 0` 으로 호출해서 요약이 끝나면 바로 GPU에서 내려가게 합니다.
6. 요약은 조각 `SUMMARY_GROUP_CHUNKS`개(기본 6개 = 30분)씩 묶어 **부분 요약**(각 조각의 `[HH:MM:SS]` 시각 포함)을 만든 뒤 합쳐서 **최종 요약**을 만듭니다. 묶음이 하나뿐이면 바로 최종 요약을 만듭니다. 최종 요약 형식:

   ```
   ## 한 줄 요약
   ## 핵심 내용
   ## 시간대별 정리      (- [HH:MM:SS] 내용)
   ## 용어·키워드
   ## 복습 질문         (3~5개)
   ```

   수업에 일본어·영어가 섞여 있어도 한국어로 정리하고 원어는 괄호에 병기합니다. 예: `재고 회전율(在庫回転率)`.

---

## 2. 윈도우 11 설치

### 2-1. Python

- **Python 3.12** (또는 3.11) 64비트를 python.org에서 설치합니다. 설치 화면에서 **"Add python.exe to PATH"** 와 **"py launcher"** 를 체크하세요.
- 3.13 이상은 일부 의존 패키지(onnxruntime, av 등) 휠이 늦게 나오는 경우가 있어서 3.12를 권장합니다. `run_worker.bat` 는 `py -3.12` → `py -3.11` → `python` 순서로 찾아서 가상환경을 만듭니다.
- 확인: `py -3.12 --version`

### 2-2. NVIDIA 드라이버와 CUDA 라이브러리

faster-whisper는 내부적으로 **CTranslate2**를 쓰고, GPU로 돌리려면 **CUDA 12용 cuBLAS**와 **CUDA 12용 cuDNN 9**가 필요합니다. (PyTorch는 필요 없습니다.)

1. NVIDIA 드라이버를 최신으로 업데이트합니다 (RTX 50 시리즈는 최신 드라이버 필수). `nvidia-smi` 가 실행되면 OK.
2. cuBLAS·cuDNN DLL을 준비합니다. 아래 중 **하나**만 하면 됩니다.

   **방법 A — 공식 설치 (faster-whisper 문서의 권장 방법)**
   - [CUDA Toolkit 12.x](https://developer.nvidia.com/cuda-downloads) 설치 (RTX 50 시리즈는 **12.8 이상**). 설치하면 `cublas64_12.dll` 이 있는 `...\CUDA\v12.x\bin` 이 PATH에 들어갑니다.
   - [cuDNN 9 for CUDA 12](https://developer.nvidia.com/cudnn) 윈도우 설치 프로그램 실행. 설치 후 `cudnn64_9.dll` 등이 있는 `bin\12.x` 폴더가 PATH에 없으면 시스템 환경 변수 PATH에 직접 추가합니다.

   **방법 B — Purfview 라이브러리 묶음 (faster-whisper 문서에 소개된 방법, 설치 없이 간단)**
   - [Purfview/whisper-standalone-win 의 libs 릴리스](https://github.com/Purfview/whisper-standalone-win/releases/tag/libs)에서 CUDA 12용 압축 파일을 받습니다.
   - 압축을 풀어 나온 DLL들(`cublas64_12.dll`, `cublasLt64_12.dll`, `cudnn*.dll` 등)을 **`worker\cuda_libs\`** 폴더에 넣습니다.
   - `worker.py` 가 시작할 때 `worker\cuda_libs` 를 자동으로 DLL 검색 경로에 추가합니다 (PATH 수정 불필요).

   > 참고: `pip install nvidia-cublas-cu12 nvidia-cudnn-cu12` 는 리눅스용 방법입니다. 윈도우용 휠이 버전에 따라 없을 수 있어서 윈도우에서는 위 A 또는 B를 쓰세요. (pip로 설치된 경우 `worker.py`가 `site-packages\nvidia\*\bin` 도 자동으로 경로에 추가하긴 합니다.)

### 2-3. RTX 5060 (Blackwell) 주의

RTX 50 시리즈(Blackwell, sm_120)가 GPU로 돌아가는지는 **pip로 설치되는 CTranslate2 빌드가 이 GPU를 지원하는지**에 달려 있습니다. 설치 후 반드시 아래 명령으로 바로 확인하세요 (`worker` 폴더에서, `.venv` 생성 후):

```bat
.venv\Scripts\python.exe -c "import ctranslate2; print('CUDA 장치 수:', ctranslate2.get_cuda_device_count()); print(ctranslate2.get_supported_compute_types('cuda'))"
run_worker.bat --self-test
```

- `CUDA 장치 수: 1` 이고 self-test의 Whisper 항목이 **통과**면 GPU 사용 가능.
- `cublas64_12.dll`/`cudnn` 관련 "not found" 오류 → 2-2를 다시 확인.
- "no kernel image is available", "invalid device function" 같은 오류 → 현재 CTranslate2 빌드가 Blackwell을 지원하지 않는 것입니다. `pip install -U ctranslate2` 로 최신 버전을 받아 보고, 그래도 안 되면 **임시로 CPU**로 돌리세요. `.env`:

  ```
  WHISPER_DEVICE=cpu
  WHISPER_COMPUTE_TYPE=int8
  ```

  CPU에서는 large-v3가 꽤 느립니다(5분 조각에 수 분 이상). 급하면 `WHISPER_MODEL=medium` 이나 `small` 로 낮추세요. Ollama 요약은 Whisper와 별개라 GPU를 그대로 씁니다.

### 2-4. Ollama 모델

Ollama는 별도로 설치돼 있다고 가정합니다. 요약 모델을 받아 둡니다:

```bat
ollama pull qwen2.5:7b-instruct
```

다른 모델을 쓰려면 받은 뒤 `.env`의 `OLLAMA_MODEL`을 바꾸세요 (`ollama list` 로 정확한 이름 확인). 요약은 `num_ctx 16384` 로 호출하므로 7B급 Q4 모델이 8GB VRAM에 맞습니다.

### 2-5. .env 설정

```bat
cd worker
copy .env.example .env
notepad .env
```

| 키 | 기본값 | 설명 |
|---|---|---|
| `SERVER_URL` | — | 서버 주소. 집 안이면 `http://홈서버IP:8090`, 밖이면 Cloudflare Tunnel 주소 `https://...` (끝에 `/` 없이) |
| `WORKER_KEY` | — | **서버의 `STUDYNOTE_WORKER_KEY` 환경 변수와 똑같은 값** |
| `WORKER_ID` | 컴퓨터 이름 | 서버 job에 `locked_by` 로 기록되는 이름 |
| `POLL_INTERVAL` | 5 | 할 일이 없을 때 다시 물어보는 간격(초) |
| `WHISPER_MODEL` | large-v3 | faster-whisper 모델 (첫 실행 때 Hugging Face에서 자동 다운로드, 약 3GB) |
| `WHISPER_DEVICE` | cuda | `cuda` 또는 `cpu` |
| `WHISPER_COMPUTE_TYPE` | int8_float16 | GPU: `int8_float16`/`float16`, CPU: `int8` |
| `OLLAMA_URL` | http://localhost:11434 | |
| `OLLAMA_MODEL` | qwen2.5:7b-instruct | |
| `SUMMARY_GROUP_CHUNKS` | 6 | 부분 요약 한 묶음의 조각 수 (조각 1개 = 5분) |
| `TMP_DIR` | 시스템 임시 폴더\studynote-worker | 받은 음성 임시 저장 (처리 후 삭제) |

**워커 키 만들기/확인**: 워커 키는 서버와 워커가 공유하는 비밀번호입니다. 서버를 띄울 때 쓰는 환경 변수 `STUDYNOTE_WORKER_KEY` 값이 곧 워커 키입니다. 아직 없다면 긴 랜덤 문자열을 하나 만들어 양쪽에 똑같이 넣으세요.

```bash
# 홈서버(리눅스)에서 생성 예
openssl rand -hex 32
```

서버(systemd 서비스, `.env`, 또는 실행 스크립트)에 `STUDYNOTE_WORKER_KEY=<생성값>` 를 넣고 서버 재시작 → 워커 `.env` 의 `WORKER_KEY=<같은 값>`. 서버에 키가 비어 있으면 워커 API는 항상 401입니다.

### 2-6. 점검과 실행

```bat
cd worker
run_worker.bat --self-test
```

처음 실행하면 `.venv` 를 만들고 패키지를 설치합니다(몇 분). self-test는 다음을 확인하고 한국어로 결과를 출력합니다.

1. **서버 인증**: `GET /api/worker/chunks/0/audio` 를 워커 키와 함께 호출 — 404면 키 OK, 401이면 키가 틀림 (일을 가져가지 않는 안전한 확인 방법)
2. **Whisper**: 1초짜리 무음 WAV를 만들어 모델 로딩 + 받아쓰기 (첫 실행은 모델 다운로드 때문에 오래 걸림)
3. **Ollama**: `/api/tags` 에 `OLLAMA_MODEL` 이 있는지

모두 통과하면 실행:

```bat
run_worker.bat
```

- **Ctrl+C 한 번**: 지금 하는 일을 끝내고 결과를 보고한 뒤 종료
- **Ctrl+C 두 번**: 지금 하는 일을 버리고 즉시 종료 (서버에 재시도 가능 실패로 돌려보내고, 그것도 안 되면 서버 lease 15분이 지나면 다시 배정됨)

`requirements.txt` 가 바뀌면 다음 실행 때 자동으로 다시 설치합니다.

---

## 3. 윈도우: 로그인할 때 자동 실행 (작업 스케줄러)

1. `Win + R` → `taskschd.msc`
2. 오른쪽 **작업 만들기…** (기본 작업 만들기 아님)
3. **일반** 탭
   - 이름: `StudyNote Worker`
   - **"사용자가 로그온할 때만 실행"** 선택 (Ollama가 사용자 세션에서 돌기 때문)
   - "가장 높은 수준의 권한으로 실행"은 체크하지 않아도 됩니다.
4. **트리거** 탭 → 새로 만들기 → 작업 시작: **로그온할 때**, 특정 사용자: 본인, 지연 시간: **1분** (Ollama·네트워크가 먼저 뜨도록)
5. **동작** 탭 → 새로 만들기
   - 프로그램/스크립트: `C:\Windows\System32\cmd.exe`
   - 인수 추가: `/c run_worker.bat >> worker.log 2>&1`
   - 시작 위치: `worker` 폴더 전체 경로 (예: `C:\studynote\worker`)
6. **조건** 탭 → **"컴퓨터의 AC 전원이 켜져 있는 경우에만 작업 시작"** 체크 해제 (배터리에서도 돌리려면), "절전 모드 해제" 는 취향
7. **설정** 탭
   - "작업이 실패하면 다시 시작 간격": **1분**, 다시 시작 시도 횟수: **3**
   - **"다음 시간 이상 작업이 실행되면 중지"** 체크 해제 (워커는 계속 돌아야 함)
   - "요청 시 실행 중인 작업이 끝나지 않으면 강제로 작업 중지" 체크
8. 확인 → 목록에서 우클릭 **실행** 으로 테스트 → `worker\worker.log` 에 `워커 시작` 이 찍히면 성공

멈추려면 작업 스케줄러에서 **끝내기**. 이 경우 진행 중이던 일은 서버 lease(15분)가 지나면 자동으로 다시 배정됩니다.

> 노트북이 절전 모드에 들어가면 워커도 멈춥니다. 녹음이 많은 날은 전원 설정에서 "전원 연결 시 절전 안 함"으로 두세요.

---

## 4. 우분투 24.04 설치 (듀얼 부팅 쪽)

### 4-1. 기본 패키지와 드라이버

```bash
sudo apt update
sudo apt install -y python3 python3-venv python3-pip
sudo ubuntu-drivers install     # NVIDIA 드라이버 (RTX 50 시리즈는 570 이상 오픈 커널 모듈 드라이버)
sudo reboot
nvidia-smi
```

우분투 24.04 기본 Python은 3.12라서 그대로 쓰면 됩니다.

### 4-2. CUDA 라이브러리 (pip 방식, 리눅스 전용)

```bash
cd ~/studynote/worker
./run_worker.sh --self-test          # 처음 한 번: .venv 생성 + requirements 설치 (CUDA 없으면 Whisper 항목 실패해도 OK)
.venv/bin/pip install nvidia-cublas-cu12 "nvidia-cudnn-cu12==9.*"
```

이 라이브러리는 `LD_LIBRARY_PATH` 가 Python 시작 **전에** 잡혀 있어야 하는데, `run_worker.sh` 가 `.venv` 안의 `nvidia.cublas.lib`, `nvidia.cudnn.lib` 경로를 찾아서 자동으로 설정합니다.

Blackwell 지원 확인과 CPU 임시 전환은 윈도우와 같습니다:

```bash
LD_LIBRARY_PATH=$(.venv/bin/python -c 'import nvidia.cublas.lib,nvidia.cudnn.lib;print(list(nvidia.cublas.lib.__path__)[0]+":"+list(nvidia.cudnn.lib.__path__)[0])') \
  .venv/bin/python -c "import ctranslate2; print('CUDA 장치 수:', ctranslate2.get_cuda_device_count())"
./run_worker.sh --self-test
```

안 되면 `.env` 에 `WHISPER_DEVICE=cpu`, `WHISPER_COMPUTE_TYPE=int8`.

### 4-3. Ollama 모델

```bash
ollama pull qwen2.5:7b-instruct
```

### 4-4. 설정과 실행

```bash
cp .env.example .env
nano .env
chmod +x run_worker.sh
./run_worker.sh --self-test
./run_worker.sh
```

---

## 5. 우분투: systemd 사용자 서비스로 자동 실행

워커 폴더가 `~/studynote/worker` 라고 가정합니다. 다르면 경로를 바꾸세요.

`~/.config/systemd/user/studynote-worker.service` 파일 생성:

```bash
mkdir -p ~/.config/systemd/user
nano ~/.config/systemd/user/studynote-worker.service
```

내용 (전체):

```ini
[Unit]
Description=StudyNote transcription/summary worker
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=%h/studynote/worker
ExecStart=%h/studynote/worker/run_worker.sh
Restart=on-failure
RestartSec=30
# Ctrl+C 한 번과 같은 효과: 지금 하는 일을 마치고 종료
KillSignal=SIGINT
# 요약 한 번(최대 10분)을 기다릴 수 있게 넉넉히. 넘으면 강제 종료(서버 lease 만료 후 재배정)
TimeoutStopSec=900
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=default.target
```

등록과 시작:

```bash
systemctl --user daemon-reload
systemctl --user enable --now studynote-worker.service
systemctl --user status studynote-worker.service
journalctl --user -u studynote-worker.service -f      # 로그 보기
```

로그인하지 않아도(부팅만 해도) 돌게 하려면:

```bash
sudo loginctl enable-linger "$USER"
```

멈추기/재시작: `systemctl --user stop studynote-worker` / `systemctl --user restart studynote-worker`

> Ollama를 공식 설치 스크립트로 깔았다면 시스템 서비스(`ollama.service`)로 이미 돌고 있습니다. 사용자 서비스에서는 시스템 서비스 순서를 지정할 수 없지만, 워커는 Ollama가 아직 안 떠 있으면 그 SUMMARIZE job을 재시도 가능 실패로 돌려보내므로 문제없습니다.

---

## 6. 문제 해결

| 증상 | 확인 |
|---|---|
| `워커 인증 실패(401)` | `.env` 의 `WORKER_KEY` 와 서버 `STUDYNOTE_WORKER_KEY` 가 같은지, 서버를 재시작했는지 |
| self-test 서버 항목이 403/HTML 응답 | Cloudflare Access 같은 앞단 인증이 `/api/worker/**` 를 막고 있는지. LAN 주소로 먼저 시험 |
| `서버 연결 실패` 가 계속 | `SERVER_URL` 오타, 홈서버 방화벽, 포트(기본 8090) |
| `cublas64_12.dll` / `libcudnn` 없음 | 2-2 / 4-2 다시 확인 |
| `GPU 메모리 부족(CUDA OOM)` | 다른 GPU 프로그램(게임, 브라우저 하드웨어 가속) 종료. 계속되면 `WHISPER_COMPUTE_TYPE=int8` 또는 더 작은 Ollama 모델 |
| 요약이 `Ollama 연결 실패` | `ollama serve` 가 떠 있는지, `OLLAMA_URL` |
| 받아쓰기가 이상한 반복 문장 | 무음 구간 환각입니다. VAD 필터가 켜져 있어 대부분 걸러지지만, 녹음 음량이 너무 작지 않은지 확인 |
