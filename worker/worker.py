"""StudyNote 받아쓰기·요약 워커.

서버(Spring Boot)의 워커 API에서 job을 하나씩 가져와
TRANSCRIBE(faster-whisper)와 SUMMARIZE(LLM 요약)를 처리한다.

요약 LLM은 두 가지 중 하나를 쓴다 (.env의 LLM_BACKEND):
    ollama : Ollama (기본값, 예전 방식 — 16K 컨텍스트라 녹음을 구간별로 나눠 계층 요약)
    openai : llama.cpp llama-server 같은 OpenAI 호환 서버 (Qwen4-35B-A3B 등, 긴 컨텍스트로 한 번에 요약)

사용법:
    python worker.py              # 워커 실행
    python worker.py --self-test  # 서버·Whisper·LLM 점검
"""

from __future__ import annotations

import argparse
import gc
import shutil
import subprocess
import logging
import os
import re
import signal
import socket
import sys
import tempfile
import threading
import time
import uuid
import wave
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Optional

import requests
from dotenv import load_dotenv
# >>> tinyasr
import caption_merge
import term_fix
import tinyasr_engine
# <<< tinyasr

SCRIPT_DIR = Path(__file__).resolve().parent

log = logging.getLogger("studynote.worker")

HEARTBEAT_INTERVAL_SEC = 60
MAX_BACKOFF_SEC = 60
HTTP_TIMEOUT = (10, 60)  # (connect, read)
AUDIO_DOWNLOAD_TIMEOUT = (10, 300)
OLLAMA_TIMEOUT = 600
OLLAMA_NUM_CTX = 16384
OLLAMA_TEMPERATURE = 0.1
OLLAMA_NUM_PREDICT = 4096  # 한 번에 쓰는 출력 상한(토큰)
OLLAMA_KEEP_ALIVE = "2m"  # 한 요약 안에서 여러 번 부를 때 모델을 다시 올리지 않게. 요약 끝나면 곧 내려간다
# 한 번에 Ollama에 넣는 원문/부분요약 글자 수 상한.
# 한국어는 대략 1~1.5자에 1토큰이라, 16384토큰 안에 지시문+원문+출력(4096)이 들어가려면 원문은 9000자 안팎이 안전하다.
MAX_GROUP_CHARS = 9000
MAX_MERGE_CHARS = 9000
# 검증 단계: 정리+근거를 같이 넣으므로 조금 더 짧게
MAX_VERIFY_CHARS = 14000


def summary_verify_enabled() -> bool:
    """.env는 load_config()에서 읽히므로, 모듈을 불러올 때가 아니라 쓸 때 확인한다."""
    return os.getenv("SUMMARY_VERIFY", "1").strip().lower() not in ("0", "false", "no", "off")


def min_summary_chars() -> int:
    """이보다 받아쓴 글자가 적으면 요약하지 않는다 (지어내기 방지)."""
    try:
        return int(os.getenv("SUMMARY_MIN_CHARS", "300"))
    except ValueError:
        return 300


REPORT_RETRY_LIMIT = 10

# 받아쓰기 중 GPU 메모리 부족(CUDA OOM)이 나면 서버에 바로 실패를 보고하지 않고,
# Whisper를 내려놓고 잠깐 기다렸다가 같은 조각을 다시 받아쓴다 (다른 프로그램이 GPU를 잠깐 쓰고 있는 경우 대비).
OOM_LOCAL_RETRIES = 10
OOM_LOCAL_WAIT_SEC = 60

# OpenAI 호환 LLM(llama-server)용 기본값. .env로 바꿀 수 있다.
LLM_TIMEOUT = 1800
# 한국어 원문일 때 중국어 한자가 섞여 나오지 않게 막는 문법. 원문에 한자·가나가 있으면(일본어 수업 등) 쓰지 않는다.
NO_HAN_GRAMMAR = r"root ::= [^\u3000-\u303F\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]*"
_HAN_OR_KANA_RE = re.compile(r"[\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]")
_HANGUL_RE = re.compile(r"[가-힣]")
_HAN_ONLY_RE = re.compile(r"[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]")
_SOURCE_BLOCK_RE = re.compile(r"--- 받아쓰기 원문 시작 ---(.*?)--- 받아쓰기 원문 끝 ---", re.DOTALL)


def has_real_japanese(text: str) -> bool:
    """한자·가나가 50자 이상이고, 한글+한자+가나 중 3% 이상이면 일본어가 실제로 섞인 녹음으로 본다."""
    cjk = len(_HAN_OR_KANA_RE.findall(text))
    if cjk < 50:
        return False
    hangul = len(_HANGUL_RE.findall(text))
    return cjk / max(1, cjk + hangul) >= 0.03


def build_han_grammar(prompt: str, enabled: bool) -> tuple[Optional[str], str]:
    """요청에 붙일 한자 제한 문법과 로그용 설명.

    - 한국어 녹음: 한자와 한자 문장부호를 전부 막는다.
    - 일본어가 섞인 녹음: 받아쓰기 원문에 나온 한자만 쓸 수 있게 한다.
      원문에 없는 한자(중국어 간체자·중국어 문장)는 쓸 수 없다. 가나는 그대로 쓸 수 있다.
    """
    if not enabled:
        return None, "끔"
    match = _SOURCE_BLOCK_RE.search(prompt)
    source = match.group(1) if match else prompt
    if not has_real_japanese(source):
        return NO_HAN_GRAMMAR, "전체"
    allowed = "".join(sorted(set(_HAN_ONLY_RE.findall(source))))
    if not allowed:
        return r"root ::= [^\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]*", "원문한자 0자"
    grammar = r"root ::= ( [^\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF] | [" + allowed + r"] )*"
    return grammar, f"원문한자 {len(allowed)}자만"

FAILED_CHUNK_MARKER = "[이 구간 받아쓰기 실패]"
SILENT_CHUNK_MARKER = "(말소리 없음)"
EMPTY_SUMMARY = "(받아쓴 내용 없음)"
OVERVIEW_HEADING = "### 개요"
ACTION_HEADING = "### 액션 아이템"
FINAL_SECTIONS = [
    OVERVIEW_HEADING,
]


# ---------------------------------------------------------------------------
# 설정
# ---------------------------------------------------------------------------


@dataclass
class Config:
    server_url: str
    worker_key: str
    worker_id: str
    poll_interval: float
    whisper_model: str
    whisper_device: str
    whisper_compute_type: str
    ollama_url: str
    ollama_model: str
    summary_group_chunks: int
    tmp_dir: Path
    whisper_hotwords: Optional[str] = None
    llm_backend: str = "ollama"
    llm_url: str = "http://127.0.0.1:8081"
    llm_model: str = "qwen4"
    llm_api_key: Optional[str] = None
    llm_max_input_chars: int = 80000
    llm_max_verify_chars: int = 90000
    llm_max_tokens: int = 6144
    llm_temperature: float = 0.7
    llm_block_han: bool = True

    @property
    def model_label(self) -> str:
        return self.llm_model if self.llm_backend == "openai" else self.ollama_model


def _env_int(name: str, default: int, minimum: int) -> int:
    raw = os.getenv(name, "").strip()
    if not raw:
        return default
    try:
        value = int(raw)
    except ValueError:
        log.warning("%s 값이 숫자가 아닙니다(%r). 기본값 %d 사용", name, raw, default)
        return default
    return max(minimum, value)


def _env_float(name: str, default: float, minimum: float) -> float:
    raw = os.getenv(name, "").strip()
    if not raw:
        return default
    try:
        value = float(raw)
    except ValueError:
        log.warning("%s 값이 숫자가 아닙니다(%r). 기본값 %s 사용", name, raw, default)
        return default
    return max(minimum, value)


def load_config() -> Config:
    load_dotenv(SCRIPT_DIR / ".env")
    load_dotenv()  # 현재 폴더의 .env (있으면, 이미 설정된 값은 덮어쓰지 않음)

    tmp_raw = os.getenv("TMP_DIR", "").strip()
    tmp_dir = Path(tmp_raw) if tmp_raw else Path(tempfile.gettempdir()) / "studynote-worker"

    return Config(
        server_url=os.getenv("SERVER_URL", "http://localhost:8090").strip().rstrip("/"),
        worker_key=os.getenv("WORKER_KEY", "").strip(),
        worker_id=os.getenv("WORKER_ID", "").strip() or socket.gethostname(),
        poll_interval=_env_float("POLL_INTERVAL", 5.0, 1.0),
        whisper_model=os.getenv("WHISPER_MODEL", "").strip() or "large-v3",
        whisper_device=os.getenv("WHISPER_DEVICE", "").strip() or "cuda",
        whisper_compute_type=os.getenv("WHISPER_COMPUTE_TYPE", "").strip() or "int8_float16",
        ollama_url=(os.getenv("OLLAMA_URL", "").strip() or "http://localhost:11434").rstrip("/"),
        ollama_model=os.getenv("OLLAMA_MODEL", "").strip() or "qwen2.5:7b-instruct",
        summary_group_chunks=_env_int("SUMMARY_GROUP_CHUNKS", 4, 1),
        tmp_dir=tmp_dir,
        whisper_hotwords=os.getenv("WHISPER_HOTWORDS", "").strip() or None,
        llm_backend=(os.getenv("LLM_BACKEND", "").strip().lower() or "ollama"),
        llm_url=(os.getenv("LLM_URL", "").strip() or "http://127.0.0.1:8081").rstrip("/"),
        llm_model=os.getenv("LLM_MODEL", "").strip() or "qwen4",
        llm_api_key=os.getenv("LLM_API_KEY", "").strip() or None,
        llm_max_input_chars=_env_int("LLM_MAX_INPUT_CHARS", 80000, 5000),
        llm_max_verify_chars=_env_int("LLM_MAX_VERIFY_CHARS", 90000, 5000),
        llm_max_tokens=_env_int("LLM_MAX_TOKENS", 6144, 512),
        llm_temperature=_env_float("LLM_TEMPERATURE", 0.7, 0.0),
        llm_block_han=os.getenv("LLM_BLOCK_HAN", "1").strip().lower() not in ("0", "false", "no", "off"),
    )


def setup_logging() -> None:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)-7s [%(threadName)s] %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
        stream=sys.stdout,
    )


def add_windows_cuda_dll_dirs() -> None:
    """Windows에서 cuBLAS/cuDNN DLL이 있을 만한 폴더를 DLL 검색 경로에 추가한다.

    - worker/cuda_libs : Purfview whisper-standalone-win 'libs' 압축을 풀어 넣는 곳
    - site-packages/nvidia/*/bin : pip로 설치한 nvidia-*-cu12 패키지
    """
    if sys.platform != "win32":
        return
    candidates: list[Path] = [SCRIPT_DIR / "cuda_libs"]
    for entry in sys.path:
        nvidia_root = Path(entry) / "nvidia"
        if nvidia_root.is_dir():
            for sub in ("cublas", "cudnn", "cuda_runtime", "cuda_nvrtc"):
                candidates.append(nvidia_root / sub / "bin")
    added: list[str] = []
    for path in candidates:
        if path.is_dir():
            try:
                os.add_dll_directory(str(path))
            except (OSError, AttributeError):
                pass
            added.append(str(path))
    if added:
        os.environ["PATH"] = os.pathsep.join(added + [os.environ.get("PATH", "")])


# ---------------------------------------------------------------------------
# 오류 종류
# ---------------------------------------------------------------------------


class JobError(Exception):
    """job 처리 실패. retryable=False면 서버가 바로 FAILED 처리한다."""

    def __init__(self, message: str, retryable: bool):
        super().__init__(message)
        self.retryable = retryable


class JobAbandoned(Exception):
    """job을 더 진행하지 않고 내려놓는다 (lease 상실 또는 강제 종료)."""


class ServerUnavailable(Exception):
    """서버에 연결할 수 없거나 5xx 응답."""


# ---------------------------------------------------------------------------
# 종료 제어 (Ctrl+C)
# ---------------------------------------------------------------------------


class ShutdownControl:
    """첫 Ctrl+C: 지금 job을 마치고 종료. 두 번째 Ctrl+C: 지금 job을 버리고 즉시 종료."""

    def __init__(self) -> None:
        self.stop_requested = threading.Event()
        self.abandon_requested = threading.Event()
        self._presses = 0

    def install(self) -> None:
        signal.signal(signal.SIGINT, self._handle)
        if hasattr(signal, "SIGTERM"):
            signal.signal(signal.SIGTERM, self._handle_term)
        if hasattr(signal, "SIGBREAK"):
            signal.signal(signal.SIGBREAK, self._handle_term)

    def _handle(self, signum: int, frame: Any) -> None:
        self._presses += 1
        if self._presses == 1:
            self.stop_requested.set()
            log.warning("종료 요청을 받았습니다. 지금 작업을 마치고 종료합니다. (한 번 더 누르면 작업을 버리고 즉시 종료)")
            return
        self.stop_requested.set()
        self.abandon_requested.set()
        log.warning("즉시 종료합니다. 진행 중인 작업은 서버로 돌려보냅니다.")
        raise KeyboardInterrupt

    def _handle_term(self, signum: int, frame: Any) -> None:
        self.stop_requested.set()
        self.abandon_requested.set()
        log.warning("종료 신호(%s)를 받았습니다. 진행 중인 작업을 버리고 종료합니다.", signum)
        raise KeyboardInterrupt

    def sleep(self, seconds: float) -> None:
        self.stop_requested.wait(seconds)


# ---------------------------------------------------------------------------
# 서버 API
# ---------------------------------------------------------------------------


_GPU_CACHE: dict = {"at": 0.0, "value": {}}
_GPU_LOCK = threading.Lock()


def gpu_info() -> dict:
    """nvidia-smi로 GPU 온도·메모리·사용률을 읽는다. 15초 동안은 저장해둔 값을 쓴다. 실패하면 빈 dict."""
    with _GPU_LOCK:
        if time.monotonic() - _GPU_CACHE["at"] < 15:
            return dict(_GPU_CACHE["value"])
        value: dict = {}
        exe = shutil.which("nvidia-smi")
        if exe:
            try:
                out = subprocess.run(
                    [exe, "--query-gpu=temperature.gpu,memory.used,memory.total,utilization.gpu",
                     "--format=csv,noheader,nounits"],
                    capture_output=True, text=True, timeout=5, check=False,
                ).stdout.strip().splitlines()
                if out:
                    parts = [p.strip() for p in out[0].split(",")]
                    if len(parts) == 4:
                        keys = ("gpuTempC", "gpuMemUsedMb", "gpuMemTotalMb", "gpuUtil")
                        for key, raw in zip(keys, parts):
                            try:
                                value[key] = int(float(raw))
                            except ValueError:
                                pass
            except (OSError, subprocess.SubprocessError):
                value = {}
        _GPU_CACHE["at"] = time.monotonic()
        _GPU_CACHE["value"] = value
        return dict(value)


class ServerClient:
    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.session = requests.Session()
        self.session.headers.update(
            {
                "X-Worker-Key": cfg.worker_key,
                "User-Agent": "studynote-worker/1.0",
            }
        )

    def info(self) -> dict:
        data = {"whisperModel": self.cfg.whisper_model, "ollamaModel": self.cfg.model_label}
        data.update(gpu_info())
        return data

    def url(self, path: str) -> str:
        if path.startswith("http://") or path.startswith("https://"):
            return path
        if not path.startswith("/"):
            path = "/" + path
        return self.cfg.server_url + path

    def _post(self, path: str, body: dict, timeout: Any = HTTP_TIMEOUT) -> requests.Response:
        try:
            return self.session.post(self.url(path), json=body, timeout=timeout)
        except (requests.ConnectionError, requests.Timeout) as e:
            raise ServerUnavailable(f"서버 연결 실패: {e}") from e

    def claim(self) -> Optional[dict]:
        resp = self._post("/api/worker/claim", {"workerId": self.cfg.worker_id, "info": self.info()})
        if resp.status_code == 204:
            return None
        if resp.status_code == 200:
            return resp.json()
        if resp.status_code == 401:
            raise ServerUnavailable("워커 인증 실패(401) — .env의 WORKER_KEY가 서버 STUDYNOTE_WORKER_KEY와 같은지 확인하세요")
        if resp.status_code >= 500:
            raise ServerUnavailable(f"서버 오류 {resp.status_code}: {_short(resp.text)}")
        raise ServerUnavailable(f"claim 응답 {resp.status_code}: {_short(resp.text)}")

    def heartbeat(self, job_id: int) -> int:
        resp = self._post(
            f"/api/worker/jobs/{job_id}/heartbeat",
            {"workerId": self.cfg.worker_id, "info": self.info()},
            timeout=(10, 20),
        )
        return resp.status_code

    def download_audio(self, audio_url: str, dest_dir: Path, job_id: int) -> Path:
        try:
            resp = self.session.get(self.url(audio_url), stream=True, timeout=AUDIO_DOWNLOAD_TIMEOUT)
        except (requests.ConnectionError, requests.Timeout) as e:
            raise JobError(f"음성 다운로드 연결 실패: {e}", retryable=True) from e
        with resp:
            if resp.status_code == 404:
                raise JobError("음성 파일이 서버에 없습니다(404)", retryable=False)
            if resp.status_code != 200:
                raise JobError(f"음성 다운로드 실패: HTTP {resp.status_code} {_short(resp.text)}", retryable=True)
            ext = re.sub(r"[^A-Za-z0-9]", "", resp.headers.get("X-Audio-Ext", "") or "") or "webm"
            dest_dir.mkdir(parents=True, exist_ok=True)
            path = dest_dir / f"job{job_id}-{uuid.uuid4().hex[:8]}.{ext}"
            try:
                with open(path, "wb") as f:
                    for block in resp.iter_content(chunk_size=256 * 1024):
                        if block:
                            f.write(block)
            except (requests.ConnectionError, requests.Timeout, requests.exceptions.ChunkedEncodingError) as e:
                _remove_quietly(path)
                raise JobError(f"음성 다운로드 중 연결 끊김: {e}", retryable=True) from e
            except BaseException:
                _remove_quietly(path)
                raise
        return path

    def report(self, job_id: int, kind: str, body: dict, shutdown: ShutdownControl) -> None:
        """complete/fail 보고. 연결 오류는 백오프 재시도, 409는 기록 후 넘어감."""
        path = f"/api/worker/jobs/{job_id}/{kind}"
        payload = dict(body)
        payload["workerId"] = self.cfg.worker_id
        delay = 2.0
        for attempt in range(1, REPORT_RETRY_LIMIT + 1):
            try:
                resp = self._post(path, payload)
            except ServerUnavailable as e:
                if shutdown.abandon_requested.is_set() or attempt == REPORT_RETRY_LIMIT:
                    log.error("job %s %s 보고 실패(포기): %s — 서버 lease 만료 후 다시 배정됩니다", job_id, kind, e)
                    return
                log.warning("job %s %s 보고 실패(%d/%d): %s — %.0f초 후 재시도", job_id, kind, attempt, REPORT_RETRY_LIMIT, e, delay)
                time.sleep(delay)
                delay = min(delay * 2, MAX_BACKOFF_SEC)
                continue
            if resp.status_code in (200, 204):
                log.info("job %s %s 보고 완료", job_id, kind)
                return
            if resp.status_code == 409:
                log.warning("job %s %s → 409: 이미 다른 워커에 재배정된 job입니다. 결과를 버리고 넘어갑니다", job_id, kind)
                return
            if resp.status_code >= 500 and attempt < REPORT_RETRY_LIMIT:
                log.warning("job %s %s → 서버 오류 %d — %.0f초 후 재시도", job_id, kind, resp.status_code, delay)
                time.sleep(delay)
                delay = min(delay * 2, MAX_BACKOFF_SEC)
                continue
            log.error("job %s %s 보고 거절: HTTP %d %s", job_id, kind, resp.status_code, _short(resp.text))
            return


def _short(text: str, limit: int = 300) -> str:
    text = (text or "").strip().replace("\n", " ")
    return text if len(text) <= limit else text[:limit] + "…"


def _remove_quietly(path: Optional[Path]) -> None:
    if path is None:
        return
    try:
        path.unlink(missing_ok=True)
    except OSError as e:
        log.warning("임시파일 삭제 실패 %s: %s", path, e)


# ---------------------------------------------------------------------------
# Heartbeat
# ---------------------------------------------------------------------------


class Heartbeat:
    def __init__(self, client: ServerClient, job_id: int, interval: float = HEARTBEAT_INTERVAL_SEC):
        self.client = client
        self.job_id = job_id
        self.interval = interval
        self._stop = threading.Event()
        self.lost = threading.Event()
        self._thread = threading.Thread(target=self._run, name=f"heartbeat-{job_id}", daemon=True)

    def __enter__(self) -> "Heartbeat":
        self._thread.start()
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()

    def stop(self) -> None:
        self._stop.set()
        if self._thread.is_alive() and self._thread is not threading.current_thread():
            self._thread.join(timeout=30)

    def _run(self) -> None:
        while not self._stop.wait(self.interval):
            try:
                status = self.client.heartbeat(self.job_id)
            except ServerUnavailable as e:
                log.warning("heartbeat 실패(다음 주기에 재시도): %s", e)
                continue
            except Exception as e:  # noqa: BLE001 - heartbeat 스레드는 절대 죽지 않게
                log.warning("heartbeat 예외: %s", e)
                continue
            if status == 204 or status == 200:
                log.debug("heartbeat job %s", self.job_id)
            elif status == 409:
                log.warning("heartbeat 409: job %s가 더 이상 이 워커 것이 아닙니다. 작업을 중단합니다", self.job_id)
                self.lost.set()
                return
            else:
                log.warning("heartbeat 응답 %s (job %s)", status, self.job_id)


# ---------------------------------------------------------------------------
# Whisper
# ---------------------------------------------------------------------------


class WhisperHolder:
    """WhisperModel 지연 로딩 / 해제."""

    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.model: Any = None

    def get(self) -> Any:
        if self.model is None:
            from faster_whisper import WhisperModel

            log.info(
                "Whisper 모델 로딩: %s (device=%s, compute_type=%s)",
                self.cfg.whisper_model,
                self.cfg.whisper_device,
                self.cfg.whisper_compute_type,
            )
            started = time.monotonic()
            self.model = WhisperModel(
                self.cfg.whisper_model,
                device=self.cfg.whisper_device,
                compute_type=self.cfg.whisper_compute_type,
            )
            log.info("Whisper 모델 로딩 완료 (%.1f초)", time.monotonic() - started)
        return self.model

    def unload(self) -> None:
        if self.model is not None:
            log.info("Whisper 모델 해제 (GPU 메모리 반환)")
            model = self.model
            self.model = None
            del model
            gc.collect()


def _is_cuda_oom(e: BaseException) -> bool:
    text = str(e).lower()
    return "out of memory" in text or "cuda_error_out_of_memory" in text or "cudaerrormemoryallocation" in text


def _is_decode_error(e: BaseException) -> bool:
    module = type(e).__module__ or ""
    return module == "av" or module.startswith("av.")


def decode_audio_file(path: Path) -> Any:
    """음성 파일을 16kHz mono float32 배열로 디코드. 비었거나 깨졌으면 영구 오류."""
    from faster_whisper import decode_audio

    if path.stat().st_size == 0:
        raise JobError("음성 파일이 비어 있습니다(0바이트)", retryable=False)
    try:
        audio = decode_audio(str(path), sampling_rate=16000)
    except Exception as e:  # noqa: BLE001
        if _is_decode_error(e):
            raise JobError(f"음성 디코딩 실패(파일 손상): {type(e).__name__}: {e}", retryable=False) from e
        raise JobError(f"음성 디코딩 중 오류: {type(e).__name__}: {e}", retryable=True) from e
    if audio is None or len(audio) == 0:
        raise JobError("음성 디코딩 결과가 비어 있습니다(소리 데이터 없음 또는 손상된 파일)", retryable=False)
    return audio


def _overlap_seconds(value: Any) -> float:
    """payload의 leadMs/tailMs(ms) → 초. 없거나 이상한 값이면 0 (옛 서버 호환)."""
    try:
        ms = float(value) if value is not None else 0.0
    except (TypeError, ValueError):
        return 0.0
    if ms != ms or ms <= 0:
        return 0.0
    return min(ms, 30000.0) / 1000.0


# Whisper가 조용한 구간·잡음에서 지어내는 대표적인 문장들 (유튜브 자막 학습 흔적)
_HALLUCINATION_RE = re.compile(
    r"(자막\s*제공|시청해\s*주셔서|구독\s*(과|와)?\s*좋아요|좋아요\s*(와|과)?\s*구독|다음\s*영상에서|"
    r"영상\s*끝까지|MBC\s*뉴스|KBS\s*뉴스|SBS\s*뉴스|YTN|이슬람\s*전\s*대통령|오늘의\s*주식\s*시황|"
    r"ご視聴ありがとう|チャンネル登録|字幕|Thanks for watching|Subscribe|Amara\.org|"
    r"Have\s+a\s+(nice|great|good)\s+day|See\s+you\s+(next\s+time|in\s+the\s+next))",
    re.IGNORECASE,
)


# 숫자만 길게 이어지는 줄 ("36, 37, 38, 39, …")을 찾기 위한 패턴
_NUMBER_RE = re.compile(r"\d+(?:\.\d+)?")
_NUMBER_SEPARATORS_RE = re.compile(r"[\d.,:%\-~()/\s]")
# 글자(한글·영문·가나·한자)가 하나도 없는 줄 ("↘↗↗↘…" 같은 기호 줄)
_LETTER_RE = re.compile(r"[A-Za-z\uAC00-\uD7A3\u3040-\u30FF\u4E00-\u9FFF]")


def is_number_run(text: str) -> bool:
    """숫자가 10개 이상 이어지고 줄의 대부분이 숫자면 True. Whisper가 조용한 구간에서 숫자를 끝없이 세는 환각.

    "0.7, 0.74, 0.8"처럼 짧게 숫자를 말한 줄은 살린다.
    """
    numbers = _NUMBER_RE.findall(text)
    if len(numbers) < 10:
        return False
    # 숫자·구분기호를 뺀 나머지 글자가 숫자 개수의 4분의 1 이하면 숫자 나열로 본다
    rest = _NUMBER_SEPARATORS_RE.sub("", text)
    return len(rest) <= len(numbers) * 0.25


def is_symbol_only(text: str) -> bool:
    """글자 없이 기호만 10자 이상 이어진 줄이면 True."""
    compact = "".join(text.split())
    return len(compact) >= 10 and not _LETTER_RE.search(compact) and not any(ch.isdigit() for ch in compact)


def is_hallucinated_segment(text: str, avg_logprob: float, no_speech_prob: float, compression_ratio: float) -> bool:
    """받아쓰기 결과 한 줄이 실제 말이 아니라 Whisper가 지어낸 것으로 보이면 True."""
    stripped = text.strip()
    if not stripped:
        return True
    # 숫자만 끝없이 세는 줄, 기호만 이어지는 줄
    if is_number_run(stripped) or is_symbol_only(stripped):
        return True
    # 말소리 없음 확률이 높은데 자신도 없는 줄
    if no_speech_prob > 0.6 and avg_logprob < -0.8:
        return True
    # 같은 말이 계속 반복되는 줄
    if compression_ratio > 2.4:
        return True
    # 자막·방송 멘트 류. 짧은 줄에 들어 있을 때만 버린다 (긴 설명 안에 우연히 섞인 경우는 살림)
    if _HALLUCINATION_RE.search(stripped) and len(stripped) <= 60:
        return True
    return False


def _in_window(t: float, cut_start: Optional[float], cut_end: Optional[float]) -> bool:
    if cut_start is not None and t < cut_start:
        return False
    if cut_end is not None and t >= cut_end:
        return False
    return True


def _trim_segment_text(segment: Any, cut_start: Optional[float], cut_end: Optional[float]) -> str:
    """겹침 구간 밖(창 안)에서 시작하는 단어만 이어 붙인 줄. 단어 시각이 없으면 줄 시작 시각으로 판단."""
    words = getattr(segment, "words", None)
    if not words:
        start = float(getattr(segment, "start", 0.0) or 0.0)
        return (segment.text or "").strip() if _in_window(start, cut_start, cut_end) else ""
    kept = [w.word or "" for w in words if _in_window(float(w.start or 0.0), cut_start, cut_end)]
    return "".join(kept).strip()


def _allowed_languages() -> set[str]:
    raw = os.getenv("WHISPER_LANGUAGES", "ko,ja,en")
    return {x.strip().lower() for x in raw.split(",") if x.strip()}


def _fallback_language() -> str:
    return os.getenv("WHISPER_FALLBACK_LANGUAGE", "ko").strip().lower() or "ko"


def _min_language_prob() -> float:
    try:
        return float(os.getenv("WHISPER_LANG_MIN_PROB", "0.5"))
    except ValueError:
        return 0.5


def transcribe_audio(
    whisper: WhisperHolder,
    audio: Any,
    language: Optional[str],
    should_abort: Callable[[], bool],
    hotwords: Optional[str] = None,
    lead_s: float = 0.0,
    tail_s: float = 0.0,
) -> tuple[str, Optional[str]]:
    # >>> tinyasr
    tiny_result = tinyasr_engine.try_transcribe(
        audio, language, should_abort, JobAbandoned, SILENT_CHUNK_MARKER, hotwords, lead_s, tail_s
    )
    if tiny_result is not None:
        return tiny_result
    # <<< tinyasr
    model = whisper.get()
    # 겹치는 조각: 앞 겹침(lead_s)·뒤 겹침(tail_s)의 절반 지점에서 자른다.
    # 단어 시작 시각 t가 [lead_s/2, 길이 - tail_s/2) 안에 있는 단어만 남긴다 (0이면 그쪽은 자르지 않음).
    lead_s = max(0.0, float(lead_s or 0.0))
    tail_s = max(0.0, float(tail_s or 0.0))
    duration_s = len(audio) / 16000
    cut_start = lead_s / 2 if lead_s > 0 else None
    cut_end = duration_s - tail_s / 2 if tail_s > 0 else None
    trimming = cut_start is not None or cut_end is not None
    def run(lang: Optional[str]):
        return model.transcribe(
            audio,
            language=lang,
            vad_filter=True,
            vad_parameters={"min_silence_duration_ms": 700},
            beam_size=5,
            multilingual=(lang is None),
            condition_on_previous_text=False,
            word_timestamps=True,
            hallucination_silence_threshold=2.0,
            hotwords=hotwords,
            # 자동 감지일 때 앞 30초 한 구간이 아니라 여러 구간을 보고 언어를 정한다
            language_detection_segments=4,
        )

    segments, info = run(language)
    if language is None:
        # 조용한 앞부분 때문에 엉뚱한 언어(nn 등)로 잡히면 그 언어로 받아써서 다 버려진다.
        # 허용 언어가 아니거나 확신이 낮으면 기본 언어로 다시 받아쓴다 (segments는 아직 안 돌렸으니 비용 거의 없음).
        detected = (getattr(info, "language", None) or "").lower()
        prob = float(getattr(info, "language_probability", 0.0) or 0.0)
        if detected not in _allowed_languages() or prob < _min_language_prob():
            fallback = _fallback_language()
            log.info("감지 언어 %s(확률 %.2f)를 믿기 어려워 %s로 다시 받아씀", detected or "?", prob, fallback)
            segments, info = run(fallback)
    lines: list[str] = []
    dropped = 0
    dropped_samples: list[str] = []
    previous = ""
    for segment in segments:
        if should_abort():
            raise JobAbandoned("받아쓰기 중단")
        if trimming:
            text = _trim_segment_text(segment, cut_start, cut_end)
            if not text:
                continue
        else:
            text = (segment.text or "").strip()
        if is_hallucinated_segment(
            text,
            float(getattr(segment, "avg_logprob", 0.0) or 0.0),
            float(getattr(segment, "no_speech_prob", 0.0) or 0.0),
            float(getattr(segment, "compression_ratio", 0.0) or 0.0),
        ):
            if text:
                dropped += 1
                if len(dropped_samples) < 5:
                    dropped_samples.append(text[:40])
            continue
        if text == previous:
            dropped += 1
            continue
        lines.append(text)
        previous = text
    # 진단: 이 조각에서 말소리로 판단된 시간 (VAD 통과분). 빈 조각이 '조용해서'인지 '말했는데 버려져서'인지 구분용
    speech_s = getattr(info, "duration_after_vad", None)
    total_s = getattr(info, "duration", None) or duration_s
    if speech_s is not None:
        log.info("말소리 %.0f초 / %.0f초", float(speech_s), float(total_s))
    if dropped:
        log.info("지어낸 것으로 보이는 줄 %d개 제외: %s", dropped, " | ".join(dropped_samples))
    if not lines:
        return SILENT_CHUNK_MARKER, getattr(info, "language", None)
    return "\n".join(lines), getattr(info, "language", None)


# ---------------------------------------------------------------------------
# 요약 (계층)
# ---------------------------------------------------------------------------


def format_hms(offset_ms: Any) -> str:
    try:
        total = int(offset_ms) // 1000
    except (TypeError, ValueError):
        total = 0
    total = max(0, total)
    hours, rem = divmod(total, 3600)
    minutes, seconds = divmod(rem, 60)
    return f"{hours:02d}:{minutes:02d}:{seconds:02d}"


def chunk_has_content(chunk: dict) -> bool:
    text = (chunk.get("text") or "").strip()
    return bool(text) and text not in (FAILED_CHUNK_MARKER, SILENT_CHUNK_MARKER)


def render_chunk(chunk: dict) -> str:
    text = (chunk.get("text") or "").strip()
    if not text or text == SILENT_CHUNK_MARKER:
        text = "(이 구간은 말소리 없음)"
    return f"[{format_hms(chunk.get('offsetMs'))}]\n{text}"


def group_chunks(chunks: list[dict], group_size: int, max_chars: int = MAX_GROUP_CHARS) -> list[list[dict]]:
    """chunk를 group_size개씩 묶되, 한 묶음의 글자 수가 max_chars를 넘지 않게 자른다.

    내용이 하나도 없는 묶음(말소리 없음/실패만)은 버린다.
    """
    ordered = sorted(chunks, key=lambda c: (int(c.get("seq") or 0), int(c.get("offsetMs") or 0)))
    groups: list[list[dict]] = []
    current: list[dict] = []
    current_chars = 0
    for chunk in ordered:
        size = len(render_chunk(chunk))
        if current and (len(current) >= group_size or current_chars + size > max_chars):
            groups.append(current)
            current = []
            current_chars = 0
        current.append(chunk)
        current_chars += size
    if current:
        groups.append(current)
    return [g for g in groups if any(chunk_has_content(c) for c in g)]


SYSTEM_PROMPT = (
    "당신은 녹음 받아쓰기를 읽고, 그 자리에 없던 사람도 이해할 수 있는 정리 노트를 만드는 한국어 조교입니다. "
    "녹음은 수업·강의, 팀 회의, 영상·방송 시청 중 하나입니다. "
    "받아쓰기는 음성 인식 결과라 잘못 들린 단어가 많습니다. 문맥상 확실할 때만 바로잡으세요 "
    "(예: '터뜨리심'→TurtleSim, '로스'→ROS, '퍼블리서'→퍼블리셔). 확실하지 않은 단어는 쓰지 마세요. "
    "본론과 관계없는 내용은 버리세요: 쉬는 시간 잡담(게임, 음식, 사람 이야기), 배경에서 들린 다른 뉴스·광고 소리, "
    "음성 인식이 지어낸 엉뚱한 문장(예: '자막 제공', '다음 영상에서 만나요', 맥락 없는 정치인·뉴스 문장). "
    "단, 과제·실습 지시·공지·일정·시험 이야기는 잡담 중에 나왔더라도 반드시 남기세요. "
    "원문에 없는 내용을 지어내지 마세요. 원문에 없는 조언·평가·전망을 덧붙이지 마세요. "
    "사람·회사·제품·게임 이름, 숫자, 날짜, 인상적인 표현과 별명은 원문 그대로 살리세요. "
    "한국어로만 쓰세요. 원문이 한국어인데 영어·일본어 단어로 바꿔 쓰지 마세요(원문에서 그 말로 말한 용어·코드는 그대로 둠). "
    "중국어 문장이나 중국어 간체자는 절대 쓰지 마세요. 일본어 녹음이라도 일본어 표현은 원문에 나온 그대로만 옮기세요. "
    "결과는 마크다운만 출력하고 인사말이나 설명 문장은 쓰지 마세요."
)

NOTE_STYLE = """노트 작성 방식:
- 다룬 내용을 주제별로 나눠 각 주제를 '### 주제 이름' 제목으로 쓰세요. 제목은 내용을 보고 직접 짓습니다 (예: '### ROS2 개요', '### 라스트 오리진 사례').
- 각 주제 아래에 불릿(-)으로 '무엇을 왜 어떻게' 했는지 구체적으로 쓰세요. 한 주제에 보통 3~8개.
- 세부 항목은 들여쓴 하위 불릿(    -)으로 쓰세요.
- 말한 명령어, 코드, 파일·폴더 이름, 함수 이름, 숫자, 설정 값, 예시는 빠짐없이 옮기고 명령어·코드·파일 이름은 `백틱`으로 감싸세요.
- 개념을 비교하거나 비유로 설명했다면 그 비교·비유도 남기세요. 인상적인 표현은 "따옴표"로 원문 그대로 남기세요.
- 강조하거나 주의를 준 내용은 **굵게** 표시하세요.
- 문장은 '~함', '~임', '~필요' 처럼 짧은 개조식으로 쓰세요."""

FINAL_FORMAT = f"""먼저 이 녹음이 수업·강의인지, 팀 회의인지, 영상·방송인지 판단하세요.

출력 형식 (이 순서 그대로):

### 개요

- (무엇에 대한 녹음인지 1~3줄. 첫 줄은 '수업:', '회의:', '영상:' 중 하나로 시작)

### 액션 아이템

- [ ]  (듣는 사람이 해야 할 일)

---

### (첫 번째 주제 이름)

- (내용)

### (두 번째 주제 이름)

- (내용)

(다룬 주제 수만큼 계속. 보통 4~8개)

{NOTE_STYLE}

추가 규칙:
- 액션 아이템은 말하는 사람이 듣는 사람(수강생·팀원·시청자)에게 직접 하라고 한 것, 또는 회의에서 누가 하기로 정한 것만 쓰세요. 내가 보기에 하면 좋을 일을 지어내지 마세요. 그런 것이 하나도 없으면 '### 액션 아이템' 제목과 그 아래 줄을 통째로 빼세요.
- 회의라면 정해진 일에 담당자 이름이 나왔으면 함께 쓰세요 (예: '- [ ]  모터 드라이버 토픽 이름 정리 (생수)').
- '### 과정 안내' 주제는 수업이고 공지·일정(마지막 수업, 강사 교체, 종료일, 자료 배포 등)이 실제로 있을 때만 만드세요. 영상·방송이면 만들지 마세요.
- 받아쓰기 실패 구간이나 말소리 없는 구간은 언급하지 마세요."""


def build_partial_prompt(title: str, group: list[dict], index: int, total: int) -> str:
    start = format_hms(group[0].get("offsetMs"))
    body = "\n\n".join(render_chunk(c) for c in group)
    return f"""녹음 제목: {title}
이 자료는 전체 녹음 중 {index}/{total}번째 구간입니다 (시작 {start}).

나중에 다른 구간과 합쳐 최종 노트를 만들 것이니, 이 구간에서 다룬 내용을 빠짐없이 자세하게 정리하세요.
요약하느라 세부 내용(이름, 명령어, 코드, 숫자, 예시, 설명 순서)을 버리지 마세요. 길어져도 괜찮습니다.

출력 형식:

#### 할 일·공지
- (이 구간에서 듣는 사람에게 직접 하라고 한 일, 회의에서 정한 일, 공지·일정. 없으면 '- 없음')

#### 내용
### (주제 이름)
- (내용)

{NOTE_STYLE}

--- 받아쓰기 원문 시작 ---
{body}
--- 받아쓰기 원문 끝 ---"""


def build_merge_prompt(title: str, partials: list[str]) -> str:
    joined = "\n\n".join(partials)
    return f"""녹음 제목: {title}
아래는 연속된 여러 구간의 정리입니다. 하나의 정리로 합치세요.
같은 주제는 하나의 '### 주제'로 합치고, 세부 내용(이름, 명령어, 코드, 숫자, 예시)은 줄이지 말고 그대로 두세요.
출력 형식은 입력과 같게 '#### 할 일·공지' 다음 '#### 내용' 아래에 '### 주제'들을 쓰세요.

--- 구간 정리 시작 ---
{joined}
--- 구간 정리 끝 ---"""


def build_final_from_partials_prompt(title: str, partials: list[str]) -> str:
    joined = "\n\n".join(partials)
    return f"""녹음 제목: {title}
아래는 녹음을 구간별로 나눠 정리한 내용입니다. 이것을 합쳐 전체 정리 노트를 만드세요.
구간 순서가 아니라 주제별로 재구성하고, 같은 주제는 하나로 합치세요. 세부 내용(이름, 명령어, 코드, 숫자, 예시)은 줄이지 마세요.
각 구간의 '할 일·공지' 중 규칙에 맞는 것만 '### 액션 아이템'으로 모으고, 공지·일정은 수업일 때 '### 과정 안내'로 모으세요.

{FINAL_FORMAT}

--- 구간별 정리 시작 ---
{joined}
--- 구간별 정리 끝 ---"""


def build_final_direct_prompt(title: str, group: list[dict]) -> str:
    body = "\n\n".join(render_chunk(c) for c in group)
    return f"""녹음 제목: {title}
아래는 녹음의 받아쓰기 원문입니다. 이 원문으로 전체 정리 노트를 만드세요.

{FINAL_FORMAT}

--- 받아쓰기 원문 시작 ---
{body}
--- 받아쓰기 원문 끝 ---"""


def build_verify_prompt(note: str, source: str, source_kind: str) -> str:
    """정리(note)를 근거 자료(source)와 대조해 지어낸 줄을 지우고 틀린 이름·숫자를 고치게 한다."""
    return f"""아래 [정리]는 [{source_kind}]을 보고 만든 것입니다. [정리]를 [{source_kind}]과 한 줄씩 대조해서 고치세요.

할 일:
1. [{source_kind}]에 근거가 없는 줄(지어낸 내용, 원문에 없는 조언·평가·전망, 하라고 한 적 없는 액션 아이템)은 지우세요.
2. 이름, 숫자, 날짜, 명령어, 코드가 [{source_kind}]과 다르면 [{source_kind}]에 나온 대로 고치세요.
3. 영어·일본어로 잘못 바뀐 단어가 있으면 원문의 한국어로 되돌리세요.
4. 근거가 있는 줄은 그대로 두세요. 새 내용을 더하거나 문장을 다시 쓰지 마세요.
5. 제목(###, ####)과 형식은 그대로 유지하고, 고친 [정리] 전체만 출력하세요. 설명은 쓰지 마세요.

--- 정리 시작 ---
{note}
--- 정리 끝 ---

--- {source_kind} 시작 ---
{source}
--- {source_kind} 끝 ---"""


_THINK_RE = re.compile(r"<think>.*?</think>", re.DOTALL | re.IGNORECASE)
_FENCE_RE = re.compile(r"^\s*```(?:markdown|md)?\s*\n(.*?)\n\s*```\s*$", re.DOTALL | re.IGNORECASE)


def clean_model_output(text: str) -> str:
    text = _THINK_RE.sub("", text or "").strip()
    match = _FENCE_RE.match(text)
    if match:
        text = match.group(1).strip()
    return text


def normalize_final(text: str) -> str:
    """머리말을 잘라내고 '### 개요'부터 시작하게 만든다. 제목 단계가 다르게 나와도 맞춰준다."""
    text = clean_model_output(text)
    text = re.sub(r"(?m)^#{1,4}\s*개요\s*$", OVERVIEW_HEADING, text)
    text = re.sub(r"(?m)^#{1,4}\s*액션\s*아이템\s*$", ACTION_HEADING, text)
    idx = text.find(OVERVIEW_HEADING)
    if idx < 0:
        idx = text.find(ACTION_HEADING)
    if idx > 0:
        text = text[idx:]
    return text.strip()


def missing_sections(text: str) -> list[str]:
    """빠진 것: 개요 제목, 또는 본문 주제(### ...)가 두 개 미만. 액션 아이템은 없을 수 있다."""
    missing = [h for h in FINAL_SECTIONS if not re.search(r"(?m)^" + re.escape(h) + r"\s*$", text)]
    topics = [m for m in re.findall(r"(?m)^###\s+(.+?)\s*$", text) if "액션" not in m and m.strip() != "개요"]
    if len(topics) < 2:
        missing.append("### 주제 제목(2개 이상)")
    return missing


class OllamaClient:
    def __init__(self, cfg: Config):
        self.cfg = cfg

    def chat(self, user_prompt: str, should_abort: Callable[[], bool]) -> str:
        if should_abort():
            raise JobAbandoned("요약 중단")
        body = {
            "model": self.cfg.ollama_model,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": user_prompt},
            ],
            "stream": False,
            "keep_alive": OLLAMA_KEEP_ALIVE,
            "options": {
                "num_ctx": OLLAMA_NUM_CTX,
                "num_predict": OLLAMA_NUM_PREDICT,
                "temperature": OLLAMA_TEMPERATURE,
                "top_p": 0.9,
                "repeat_penalty": 1.05,
            },
        }
        started = time.monotonic()
        try:
            resp = requests.post(f"{self.cfg.ollama_url}/api/chat", json=body, timeout=OLLAMA_TIMEOUT)
        except (requests.ConnectionError, requests.Timeout) as e:
            raise JobError(f"Ollama 연결 실패({self.cfg.ollama_url}): {e}", retryable=True) from e
        if resp.status_code != 200:
            raise JobError(f"Ollama 오류 HTTP {resp.status_code}: {_short(resp.text)}", retryable=True)
        try:
            data = resp.json()
            content = data["message"]["content"]
        except (ValueError, KeyError, TypeError) as e:
            raise JobError(f"Ollama 응답 형식 오류: {_short(resp.text)}", retryable=True) from e
        prompt_tokens = data.get("prompt_eval_count")
        output_tokens = data.get("eval_count")
        content = clean_model_output(content)
        log.info(
            "Ollama 응답 %d자 (%.1f초, 입력 %s토큰, 출력 %s토큰)",
            len(content), time.monotonic() - started, prompt_tokens, output_tokens,
        )
        if isinstance(prompt_tokens, int) and prompt_tokens >= OLLAMA_NUM_CTX - OLLAMA_NUM_PREDICT:
            # 넘친 앞부분은 Ollama가 소리 없이 잘라낸다. 그러면 모델이 못 본 내용을 지어내기 쉽다.
            log.warning(
                "입력이 모델 한도(%d토큰)에 거의 찼습니다(%d토큰). 앞부분이 잘렸을 수 있으니 SUMMARY_GROUP_CHUNKS를 줄이세요.",
                OLLAMA_NUM_CTX, prompt_tokens,
            )
        if not content:
            raise JobError("Ollama가 빈 응답을 돌려줬습니다", retryable=True)
        return content

    def unload(self) -> None:
        """GPU 메모리를 바로 돌려준다 (다음 받아쓰기 때 Whisper와 같이 8GB를 넘지 않도록)."""
        try:
            requests.post(
                f"{self.cfg.ollama_url}/api/generate",
                json={"model": self.cfg.ollama_model, "keep_alive": 0},
                timeout=(5, 30),
            )
        except requests.RequestException as e:
            log.warning("Ollama 모델 내리기 실패(무시): %s", e)


class OpenAICompatClient:
    """llama.cpp llama-server 같은 OpenAI 호환 /v1/chat/completions 서버.

    서버가 모델을 GPU에 계속 올려두는 방식이라 unload는 하지 않는다 (VRAM을 고정으로 잡고 있어 Whisper와 겹쳐도 예측 가능).
    """

    def __init__(self, cfg: Config):
        self.cfg = cfg
        self.max_input_chars = cfg.llm_max_input_chars
        self.max_verify_chars = cfg.llm_max_verify_chars

    def _headers(self) -> dict:
        headers = {"Content-Type": "application/json"}
        if self.cfg.llm_api_key:
            headers["Authorization"] = f"Bearer {self.cfg.llm_api_key}"
        return headers

    def chat(self, user_prompt: str, should_abort: Callable[[], bool]) -> str:
        if should_abort():
            raise JobAbandoned("요약 중단")
        body: dict = {
            "model": self.cfg.llm_model,
            "messages": [
                {"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": user_prompt},
            ],
            "stream": False,
            "max_tokens": self.cfg.llm_max_tokens,
            "temperature": self.cfg.llm_temperature,
            "top_p": 0.8,
            "top_k": 20,
            "min_p": 0.0,
            "presence_penalty": 1.5,
        }
        # 한국어 녹음이면 한자를 전부 막고, 일본어가 섞인 녹음이면 받아쓰기 원문에 나온 한자만 허용한다.
        grammar, han_mode = build_han_grammar(user_prompt, self.cfg.llm_block_han)
        if grammar:
            body["grammar"] = grammar
        started = time.monotonic()
        try:
            resp = requests.post(
                f"{self.cfg.llm_url}/v1/chat/completions", json=body, headers=self._headers(), timeout=LLM_TIMEOUT
            )
        except (requests.ConnectionError, requests.Timeout) as e:
            raise JobError(f"LLM 서버 연결 실패({self.cfg.llm_url}): {e}", retryable=True) from e
        if resp.status_code != 200:
            raise JobError(f"LLM 서버 오류 HTTP {resp.status_code}: {_short(resp.text)}", retryable=True)
        try:
            data = resp.json()
            choice = data["choices"][0]
            content = choice["message"]["content"] or ""
        except (ValueError, KeyError, TypeError, IndexError) as e:
            raise JobError(f"LLM 응답 형식 오류: {_short(resp.text)}", retryable=True) from e
        usage = data.get("usage") or {}
        content = clean_model_output(content)
        log.info(
            "LLM 응답 %d자 (%.1f초, 입력 %s토큰, 출력 %s토큰, 종료=%s, 한자차단=%s)",
            len(content), time.monotonic() - started,
            usage.get("prompt_tokens"), usage.get("completion_tokens"), choice.get("finish_reason"), han_mode,
        )
        if choice.get("finish_reason") == "length":
            log.warning("LLM 출력이 상한(%d토큰)에서 잘렸습니다. LLM_MAX_TOKENS를 늘리세요.", self.cfg.llm_max_tokens)
        if not content:
            raise JobError("LLM이 빈 응답을 돌려줬습니다", retryable=True)
        return content

    def unload(self) -> None:
        """llama-server는 모델을 계속 올려두므로 할 일이 없다."""
        return


def make_llm(cfg: Config) -> Any:
    if cfg.llm_backend == "openai":
        return OpenAICompatClient(cfg)
    return OllamaClient(cfg)


def verify_note(
    ollama: OllamaClient,
    note: str,
    source: str,
    source_kind: str,
    should_abort: Callable[[], bool],
    is_final: bool,
) -> str:
    """검증 단계. 결과가 망가졌으면(형식이 깨지거나 지나치게 짧아지면) 원래 정리를 그대로 쓴다."""
    if not summary_verify_enabled() or not note.strip():
        return note
    if len(note) + len(source) > getattr(ollama, "max_verify_chars", MAX_VERIFY_CHARS):
        log.info("검증 건너뜀: 정리+근거가 %d자로 너무 김", len(note) + len(source))
        return note
    checked = clean_model_output(ollama.chat(build_verify_prompt(note, source, source_kind), should_abort))
    if is_final:
        checked = normalize_final(checked)
        if missing_sections(checked) and not missing_sections(note):
            log.warning("검증 결과의 형식이 깨져 검증 전 정리를 씁니다")
            return note
    if len(checked) < len(note) * 0.4:
        log.warning("검증 결과가 너무 짧아(%d자 → %d자) 검증 전 정리를 씁니다", len(note), len(checked))
        return note
    log.info("검증 완료: %d자 → %d자", len(note), len(checked))
    return checked


def summarize_chunks(
    ollama: OllamaClient,
    title: str,
    chunks: list[dict],
    group_size: int,
    should_abort: Callable[[], bool],
) -> str:
    try:
        return _summarize_chunks(ollama, title, chunks, group_size, should_abort)
    finally:
        if hasattr(ollama, "unload"):
            ollama.unload()


def _summarize_chunks(
    ollama: OllamaClient,
    title: str,
    chunks: list[dict],
    group_size: int,
    should_abort: Callable[[], bool],
) -> str:
    title = (title or "").strip() or "녹음"
    if not any(chunk_has_content(c) for c in chunks):
        return EMPTY_SUMMARY

    # 받아쓴 말이 너무 적으면 LLM에 맡기지 않는다. 한두 문장만 주면 회의·일정·액션 아이템을 통째로 지어낸다.
    spoken = sum(len((c.get("text") or "").strip()) for c in chunks if chunk_has_content(c))
    if spoken < min_summary_chars():
        log.info("요약 건너뜀: 받아쓴 내용이 %d자뿐 (기준 %d자)", spoken, min_summary_chars())
        return (
            "### 개요\n"
            f"- 받아쓴 내용이 {spoken}자뿐이라 요약을 만들지 않았습니다. 아래 받아쓰기 전문을 확인하세요.\n"
            "- 녹음이 생각보다 일찍 멈췄다면 마이크 권한이나 녹음하던 탭이 닫혔는지 확인하세요."
        )

    # 긴 컨텍스트 LLM(openai 백엔드)은 원문이 한도 안이면 묶음 하나로 한 번에 요약한다
    max_group_chars = getattr(ollama, "max_input_chars", MAX_GROUP_CHARS)
    if max_group_chars > MAX_GROUP_CHARS:
        group_size = max(group_size, 100000)
    groups = group_chunks(chunks, group_size, max_group_chars)
    if not groups:
        return EMPTY_SUMMARY

    if len(groups) == 1:
        log.info("요약: 묶음 1개 → 바로 최종 요약")
        source = "\n\n".join(render_chunk(c) for c in groups[0])
        note = _final_with_check(ollama, build_final_direct_prompt(title, groups[0]), should_abort)
        return verify_note(ollama, note, source, "받아쓰기 원문", should_abort, is_final=True)

    partials: list[str] = []
    for i, group in enumerate(groups, start=1):
        log.info("부분 요약 %d/%d (조각 %d개, 시작 %s)", i, len(groups), len(group), format_hms(group[0].get("offsetMs")))
        partial = ollama.chat(build_partial_prompt(title, group, i, len(groups)), should_abort)
        source = "\n\n".join(render_chunk(c) for c in group)
        partials.append(verify_note(ollama, partial, source, "받아쓰기 원문", should_abort, is_final=False))

    max_merge_chars = getattr(ollama, "max_input_chars", MAX_MERGE_CHARS)
    level = 1
    while sum(len(p) for p in partials) > max_merge_chars and len(partials) > 1:
        batches = batch_partials(partials, max_merge_chars)
        log.info("중간 병합 단계 %d: 부분 요약 %d개 → %d개", level, len(partials), len(batches))
        new_partials: list[str] = []
        for items in batches:
            if len(items) == 1:
                new_partials.append(items[0])
            else:
                new_partials.append(ollama.chat(build_merge_prompt(title, items), should_abort))
        partials = new_partials
        level += 1

    log.info("최종 요약 (부분 요약 %d개)", len(partials))
    note = _final_with_check(ollama, build_final_from_partials_prompt(title, partials), should_abort)
    return verify_note(ollama, note, "\n\n".join(partials), "구간별 정리", should_abort, is_final=True)


def batch_partials(partials: list[str], max_chars: int) -> list[list[str]]:
    """연속된 부분 요약을 글자 수 상한 안에서 묶는다. 매 단계마다 개수가 반드시 줄어들게 한다."""
    batches: list[list[str]] = []
    current: list[str] = []
    current_chars = 0
    for p in partials:
        if current and current_chars + len(p) > max_chars:
            batches.append(current)
            current = []
            current_chars = 0
        current.append(p)
        current_chars += len(p)
    if current:
        batches.append(current)
    if len(batches) == len(partials):
        # 하나하나가 너무 커서 묶이지 않으면 두 개씩 강제로 합친다
        batches = [partials[i : i + 2] for i in range(0, len(partials), 2)]
    return batches


def _final_with_check(ollama: OllamaClient, prompt: str, should_abort: Callable[[], bool]) -> str:
    result = normalize_final(ollama.chat(prompt, should_abort))
    missing = missing_sections(result)
    if not missing:
        return result
    log.warning("최종 요약에 빠진 섹션 %s → 한 번 다시 요청", missing)
    retry_prompt = (
        prompt
        + "\n\n주의: 직전 출력에 다음 섹션이 빠졌습니다: "
        + ", ".join(missing)
        + ". 맨 위에 '### 개요'를 쓰고, 그 아래 내용을 '### 주제 이름' 제목 여러 개로 나눠 다시 출력하세요."
    )
    retried = normalize_final(ollama.chat(retry_prompt, should_abort))
    if len(missing_sections(retried)) <= len(missing):
        result = retried
    if missing_sections(result):
        log.warning("최종 요약 형식이 완전하지 않지만 그대로 저장합니다: 빠진 섹션 %s", missing_sections(result))
    return result


# ---------------------------------------------------------------------------
# Job 처리
# ---------------------------------------------------------------------------


class Worker:
    def __init__(self, cfg: Config, shutdown: ShutdownControl):
        self.cfg = cfg
        self.shutdown = shutdown
        self.client = ServerClient(cfg)
        self.whisper = WhisperHolder(cfg)
        self.ollama = make_llm(cfg)

    def run(self) -> None:
        log.info(
            "워커 시작: id=%s, 서버=%s, Whisper=%s/%s/%s, LLM=%s %s (%s)",
            self.cfg.worker_id,
            self.cfg.server_url,
            self.cfg.whisper_model,
            self.cfg.whisper_device,
            self.cfg.whisper_compute_type,
            self.cfg.llm_backend,
            self.cfg.model_label,
            self.cfg.llm_url if self.cfg.llm_backend == "openai" else self.cfg.ollama_url,
        )
        if not self.cfg.worker_key:
            log.error("WORKER_KEY가 비어 있습니다. .env를 확인하세요.")
        backoff = 0.0
        idle_logged = False
        try:
            while not self.shutdown.stop_requested.is_set():
                try:
                    job = self.client.claim()
                except ServerUnavailable as e:
                    backoff = min(MAX_BACKOFF_SEC, max(self.cfg.poll_interval, backoff * 2 if backoff else self.cfg.poll_interval))
                    log.warning("%s — %.0f초 후 다시 시도", e, backoff)
                    idle_logged = False
                    self.shutdown.sleep(backoff)
                    continue
                except ValueError as e:
                    backoff = min(MAX_BACKOFF_SEC, max(self.cfg.poll_interval, backoff * 2 if backoff else self.cfg.poll_interval))
                    log.warning("claim 응답 JSON 오류: %s — %.0f초 후 다시 시도", e, backoff)
                    self.shutdown.sleep(backoff)
                    continue
                backoff = 0.0
                if job is None:
                    if not idle_logged:
                        log.info("대기 중 (할 일 없음, %.0f초마다 확인)", self.cfg.poll_interval)
                        idle_logged = True
                    self.shutdown.sleep(self.cfg.poll_interval)
                    continue
                idle_logged = False
                self.process(job)
        except KeyboardInterrupt:
            log.warning("강제 종료")
        finally:
            self.whisper.unload()
            log.info("워커 종료")

    def process(self, job: dict) -> None:
        job_id = job.get("jobId")
        job_type = job.get("type")
        payload = job.get("payload") or {}
        log.info("job %s 시작: %s ref=%s (시도 %s)", job_id, job_type, job.get("refId"), job.get("attempt"))
        started = time.monotonic()
        heartbeat = Heartbeat(self.client, int(job_id))
        audio_path: Optional[Path] = None

        def should_abort() -> bool:
            return heartbeat.lost.is_set() or self.shutdown.abandon_requested.is_set()

        try:
            with heartbeat:
                if job_type == "TRANSCRIBE":
                    result, audio_path = self._transcribe(int(job_id), payload, should_abort)
                elif job_type == "SUMMARIZE":
                    result = self._summarize(payload, should_abort)
                else:
                    raise JobError(f"알 수 없는 job 종류: {job_type}", retryable=False)
            if heartbeat.lost.is_set():
                log.warning("job %s: lease를 잃었으므로 결과를 보고하지 않습니다", job_id)
                return
            self.client.report(int(job_id), "complete", result, self.shutdown)
            log.info("job %s 완료 (%.1f초)", job_id, time.monotonic() - started)
        except JobAbandoned as e:
            self._abandon(job_id, heartbeat, str(e))
        except KeyboardInterrupt:
            self._abandon(job_id, heartbeat, "워커 강제 종료")
            raise
        except JobError as e:
            log.error("job %s 실패 (retryable=%s): %s", job_id, e.retryable, e)
            if not heartbeat.lost.is_set():
                self.client.report(int(job_id), "fail", {"error": str(e)[:2000], "retryable": e.retryable}, self.shutdown)
        except Exception as e:  # noqa: BLE001 - 어떤 오류든 워커는 계속 돈다
            retryable = True
            if _is_cuda_oom(e):
                message = f"GPU 메모리 부족(CUDA OOM): {e}"
                self.whisper.unload()
            else:
                message = f"{type(e).__name__}: {e}"
            log.exception("job %s 처리 중 예외", job_id)
            if not heartbeat.lost.is_set():
                self.client.report(int(job_id), "fail", {"error": message[:2000], "retryable": retryable}, self.shutdown)
        finally:
            heartbeat.stop()
            _remove_quietly(audio_path)
            self._cleanup_job_temp(job_id)

    def _abandon(self, job_id: Any, heartbeat: Heartbeat, reason: str) -> None:
        heartbeat.stop()
        if heartbeat.lost.is_set():
            log.warning("job %s 중단: 다른 워커로 재배정됨", job_id)
            return
        log.warning("job %s 중단(%s) — 서버로 돌려보냅니다", job_id, reason)
        try:
            resp = self.client.session.post(
                self.client.url(f"/api/worker/jobs/{job_id}/fail"),
                json={"workerId": self.cfg.worker_id, "error": f"워커 중단: {reason}", "retryable": True},
                timeout=(5, 5),
            )
            log.info("job %s 반환 응답: HTTP %s", job_id, resp.status_code)
        except Exception as e:  # noqa: BLE001
            log.warning("job %s 반환 실패(%s) — 서버 lease가 만료되면 다시 배정됩니다", job_id, e)

    def _cleanup_job_temp(self, job_id: Any) -> None:
        tmp = self.cfg.tmp_dir
        if not tmp.is_dir():
            return
        for leftover in tmp.glob(f"job{job_id}-*"):
            _remove_quietly(leftover)

    def _transcribe(self, job_id: int, payload: dict, should_abort: Callable[[], bool]) -> tuple[dict, Optional[Path]]:
        chunk_id = payload.get("chunkId")
        audio_url = payload.get("audioUrl") or f"/api/worker/chunks/{chunk_id}/audio"
        language = payload.get("language") or None
        audio_path = self.client.download_audio(audio_url, self.cfg.tmp_dir, job_id)
        try:
            size = audio_path.stat().st_size
            log.info(
                "받아쓰기: 녹음 %s 조각 #%s (%s, %.1fKB, 언어=%s)",
                payload.get("recordingId"),
                payload.get("seq"),
                format_hms(payload.get("offsetMs")),
                size / 1024,
                language or "자동",
            )
            audio = decode_audio_file(audio_path)
            log.info("오디오 길이 %.1f초", len(audio) / 16000)
            lead_s = _overlap_seconds(payload.get("leadMs"))
            tail_s = _overlap_seconds(payload.get("tailMs"))
            if lead_s or tail_s:
                log.info("겹침 구간: 앞 %.1f초, 뒤 %.1f초 (절반 지점에서 자름)", lead_s, tail_s)
            text, detected = self._transcribe_with_oom_wait(audio, language, should_abort, lead_s, tail_s)
        except BaseException:
            _remove_quietly(audio_path)
            raise
        # >>> tinyasr
        text = caption_merge.merge(text, payload, len(audio) / 16000, lead_s, tail_s, SILENT_CHUNK_MARKER)
        # <<< tinyasr
        log.info("받아쓰기 결과 %d자, 감지 언어=%s", len(text), detected)
        return {"text": text, "detectedLanguage": detected}, audio_path

    def _transcribe_with_oom_wait(
        self,
        audio: Any,
        language: Optional[str],
        should_abort: Callable[[], bool],
        lead_s: float,
        tail_s: float,
    ) -> tuple[str, Optional[str]]:
        """GPU 메모리 부족이면 Whisper를 내려놓고 기다렸다가 다시 받아쓴다. heartbeat가 계속 돌므로 job은 이 워커가 쥐고 있다."""
        for attempt in range(1, OOM_LOCAL_RETRIES + 1):
            try:
                return transcribe_audio(
                    self.whisper, audio, language, should_abort, self.cfg.whisper_hotwords, lead_s=lead_s, tail_s=tail_s
                )
            except JobAbandoned:
                raise
            except Exception as e:  # noqa: BLE001
                if not _is_cuda_oom(e) or attempt == OOM_LOCAL_RETRIES:
                    raise
                self.whisper.unload()
                try:
                    import torch  # type: ignore

                    torch.cuda.empty_cache()
                except Exception:  # noqa: BLE001 - torch가 없거나 CUDA가 없으면 무시
                    pass
                info = gpu_info()
                log.warning(
                    "GPU 메모리 부족(%d/%d) — %d초 기다렸다가 같은 조각을 다시 받아씁니다 (GPU 사용 %s/%sMB)",
                    attempt, OOM_LOCAL_RETRIES, OOM_LOCAL_WAIT_SEC,
                    info.get("gpuMemUsedMb", "?"), info.get("gpuMemTotalMb", "?"),
                )
                waited = 0.0
                while waited < OOM_LOCAL_WAIT_SEC:
                    if should_abort() or self.shutdown.stop_requested.is_set():
                        raise JobAbandoned("GPU 메모리 대기 중 중단")
                    self.shutdown.sleep(5)
                    waited += 5
        raise JobError("GPU 메모리 부족이 계속되어 받아쓰기를 하지 못했습니다", retryable=True)

    def _summarize(self, payload: dict, should_abort: Callable[[], bool]) -> dict:
        self.whisper.unload()
        chunks = payload.get("chunks") or []
        # >>> tinyasr
        chunks = term_fix.fix_chunks(chunks, should_abort)
        # <<< tinyasr
        log.info("요약: 녹음 %s '%s' (조각 %d개)", payload.get("recordingId"), payload.get("title"), len(chunks))
        summary = summarize_chunks(
            self.ollama,
            payload.get("title") or "",
            chunks,
            self.cfg.summary_group_chunks,
            should_abort,
        )
        return {"summary": summary}


# ---------------------------------------------------------------------------
# 자가 점검
# ---------------------------------------------------------------------------


def write_silent_wav(path: Path, seconds: float = 1.0, rate: int = 16000) -> None:
    frames = int(seconds * rate)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(b"\x00\x00" * frames)


def self_test(cfg: Config) -> int:
    results: list[tuple[str, bool, str]] = []

    print("=" * 60)
    print("StudyNote 워커 자가 점검")
    print("=" * 60)
    print(f"워커 ID      : {cfg.worker_id}")
    print(f"서버         : {cfg.server_url}")
    print(f"Whisper      : {cfg.whisper_model} / {cfg.whisper_device} / {cfg.whisper_compute_type}")
    if cfg.llm_backend == "openai":
        print(f"LLM          : openai 호환 {cfg.llm_url} / {cfg.llm_model}")
    else:
        print(f"LLM          : Ollama {cfg.ollama_url} / {cfg.ollama_model}")
    print(f"임시 폴더    : {cfg.tmp_dir}")
    print("-" * 60)

    # 1. 서버 + 키
    if not cfg.worker_key:
        results.append(("서버 인증", False, "WORKER_KEY가 비어 있습니다 (.env 확인)"))
    else:
        try:
            resp = requests.get(
                f"{cfg.server_url}/api/worker/chunks/0/audio",
                headers={"X-Worker-Key": cfg.worker_key},
                timeout=(10, 20),
            )
            if resp.status_code == 404:
                results.append(("서버 인증", True, "서버 연결 OK, 워커 키 OK"))
            elif resp.status_code == 401:
                results.append(("서버 인증", False, "워커 키가 틀렸습니다 (서버 STUDYNOTE_WORKER_KEY와 같은 값인지 확인)"))
            else:
                results.append(("서버 인증", False, f"예상 밖 응답 HTTP {resp.status_code}: {_short(resp.text, 150)}"))
        except requests.RequestException as e:
            results.append(("서버 인증", False, f"서버에 연결할 수 없습니다: {e}"))

    # 2. Whisper
    wav_path: Optional[Path] = None
    try:
        cfg.tmp_dir.mkdir(parents=True, exist_ok=True)
        wav_path = cfg.tmp_dir / f"selftest-{uuid.uuid4().hex[:8]}.wav"
        write_silent_wav(wav_path)
        holder = WhisperHolder(cfg)
        started = time.monotonic()
        holder.get()
        load_sec = time.monotonic() - started
        started = time.monotonic()
        segments, info = holder.model.transcribe(
            str(wav_path),
            language=None,
            vad_filter=True,
            beam_size=5,
            multilingual=True,
            condition_on_previous_text=False,
        )
        list(segments)
        run_sec = time.monotonic() - started
        holder.unload()
        results.append(
            (
                "Whisper",
                True,
                f"모델 로딩 {load_sec:.1f}초, 1초 무음 처리 {run_sec:.1f}초 (device={cfg.whisper_device}, compute_type={cfg.whisper_compute_type})",
            )
        )
    except Exception as e:  # noqa: BLE001
        hint = ""
        if cfg.whisper_device == "cuda":
            hint = " → CUDA 문제라면 README의 'CUDA 문제 해결'을 보고, 임시로 WHISPER_DEVICE=cpu WHISPER_COMPUTE_TYPE=int8 로 바꿔 실행하세요"
        results.append(("Whisper", False, f"{type(e).__name__}: {e}{hint}"))
    finally:
        _remove_quietly(wav_path)

    # 3. LLM
    if cfg.llm_backend == "openai":
        try:
            headers = {"Authorization": f"Bearer {cfg.llm_api_key}"} if cfg.llm_api_key else {}
            resp = requests.get(f"{cfg.llm_url}/v1/models", headers=headers, timeout=(5, 15))
            resp.raise_for_status()
            ids = [m.get("id", "") for m in resp.json().get("data", [])]
            results.append(("LLM", True, f"llama-server 연결 OK, 올라간 모델: {', '.join(ids) if ids else '(이름 없음)'}"))
        except requests.RequestException as e:
            results.append(("LLM", False, f"LLM 서버에 연결할 수 없습니다({cfg.llm_url}): {e} → llama-server 서비스 실행 여부 확인"))
        except ValueError as e:
            results.append(("LLM", False, f"LLM 서버 응답 형식 오류: {e}"))
    else:
        _self_test_ollama(cfg, results)

    print()
    for name, ok, message in results:
        print(f"[{'통과' if ok else '실패'}] {name}: {message}")
    print("-" * 60)
    all_ok = all(ok for _, ok, _ in results)
    print("모든 점검 통과! 'run_worker' 스크립트로 워커를 실행하세요." if all_ok else "실패한 항목을 고친 뒤 다시 점검하세요.")
    return 0 if all_ok else 1


def _self_test_ollama(cfg: Config, results: list[tuple[str, bool, str]]) -> None:
    try:
        resp = requests.get(f"{cfg.ollama_url}/api/tags", timeout=(5, 15))
        resp.raise_for_status()
        names = [m.get("name", "") for m in resp.json().get("models", [])]
        wanted = cfg.ollama_model
        candidates = {wanted} if ":" in wanted else {wanted, wanted + ":latest"}
        if any(n in candidates for n in names):
            results.append(("Ollama", True, f"모델 {wanted} 있음"))
        else:
            listed = ", ".join(names) if names else "(설치된 모델 없음)"
            results.append(("Ollama", False, f"모델 {wanted} 없음 → 'ollama pull {wanted}' 실행. 설치된 모델: {listed}"))
    except requests.RequestException as e:
        results.append(("Ollama", False, f"Ollama에 연결할 수 없습니다({cfg.ollama_url}): {e} → Ollama 실행 여부 확인"))
    except ValueError as e:
        results.append(("Ollama", False, f"Ollama 응답 형식 오류: {e}"))


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="StudyNote 받아쓰기·요약 워커")
    parser.add_argument("--self-test", action="store_true", help="서버 연결·워커 키·Whisper·LLM을 점검하고 종료")
    args = parser.parse_args(argv)

    setup_logging()
    add_windows_cuda_dll_dirs()
    cfg = load_config()

    if args.self_test:
        return self_test(cfg)

    try:
        cfg.tmp_dir.mkdir(parents=True, exist_ok=True)
    except OSError as e:
        log.error("임시 폴더를 만들 수 없습니다 %s: %s", cfg.tmp_dir, e)
        return 1

    shutdown = ShutdownControl()
    shutdown.install()
    Worker(cfg, shutdown).run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
