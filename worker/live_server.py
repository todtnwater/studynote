"""StudyNote 실시간 자막 서버 (오멘에서 실행, CPU만 사용).

StudyNote 서버가 녹음 중인 소리를 1초쯤마다 보내면 TinyASR로 받아써서 바로 돌려준다.
최종 받아쓰기는 worker.py가 따로 하고, 여기 결과는 captions/ 에 적어두었다가 빠진 문장을 채우는 데 쓴다.

  POST /live/<녹음번호>      본문: 16kHz 모노 16비트 PCM, 헤더: X-Worker-Key, X-Seq, X-Language
  POST /live/<녹음번호>/end  마지막 소리를 처리하고 끝낸다
  GET  /health               상태 확인

.env 설정: WORKER_KEY(필수), LIVE_HOST, LIVE_PORT, LIVE_THREADS, LIVE_MAX_SESSIONS, TINYASR_DIR
"""

from __future__ import annotations

import ctypes
import hmac
import json
import logging
import os
import re
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional

import numpy
from dotenv import load_dotenv

import translate_engine

log = logging.getLogger("studynote.live")

SAMPLE_RATE = 16000
MODEL_FILES = {"ko": "ko.tzf", "ja": "ja.tzf", "en": "en-ru-uk.tzf"}
MAX_BODY_BYTES = 40 * SAMPLE_RATE * 2
IDLE_SECONDS = 90
# 자동 언어: 최근 5초를 1.5초마다 판별해서, 다른 언어가 두 번 연속 확실하면 모델을 바꾼다
LID_WINDOW = 5 * SAMPLE_RATE
LID_STEP = 3 * SAMPLE_RATE // 2
LID_MIN_SPEECH = 3 * SAMPLE_RATE // 2
LID_MIN_PROB = 0.8
LID_HISTORY = 12 * SAMPLE_RATE
FLOAT_POINTER = ctypes.POINTER(ctypes.c_float)
CAPTION_DIR = Path(__file__).resolve().parent / "captions"
CAPTION_KEEP_SEC = 14 * 24 * 3600
PATH_RE = re.compile(r"^/live/(\d{1,18})(/end)?$")


def env_int(name: str, default: int) -> int:
    try:
        return max(1, int(os.getenv(name, "").strip() or default))
    except ValueError:
        return default


def join_words(words: list[dict]) -> str:
    text = ""
    for word in words:
        text += ("" if not text or word.get("join") else " ") + word["text"].strip()
    return re.sub(r"([。？！])[.?!]+", r"\1", text.strip())


class Library:
    def __init__(self) -> None:
        self.root = Path(os.getenv("TINYASR_DIR", "").strip() or Path.home() / "tinyasr")
        lib = ctypes.CDLL(str(self.root / "target" / "release" / "libtinyasr.so"))
        pointer = ctypes.c_void_p
        size = ctypes.c_size_t
        text = ctypes.c_char_p
        signatures = {
            "tinyasr_load_file": ([text, text, text, size], pointer),
            "tinyasr_set_threads": ([pointer, ctypes.c_uint32], None),
            "tinyasr_session_new": ([pointer, text, pointer, ctypes.c_uint32, ctypes.c_int, text, size], pointer),
            "tinyasr_session_set_context": ([pointer, text, text, text, ctypes.c_float], None),
            "tinyasr_session_push": ([pointer, FLOAT_POINTER, size], text),
            "tinyasr_session_finish": ([pointer], text),
            "tinyasr_session_free": ([pointer], None),
            "tinylid_load": ([text, size], pointer),
            "tinylid_set_vad": ([pointer, text, size], ctypes.c_int32),
            "tinylid_speech": ([pointer, FLOAT_POINTER, size, FLOAT_POINTER], ctypes.c_int64),
            "tinylid_detect": ([pointer, FLOAT_POINTER, size, text, text, size, FLOAT_POINTER], ctypes.c_int32),
        }
        for name, (arguments, result) in signatures.items():
            function = getattr(lib, name)
            function.argtypes = arguments
            function.restype = result
        self.lib = lib
        self.models: dict[str, Any] = {}
        self.lock = threading.Lock()
        lid_bytes = (self.root / "models" / "tinylid.bin").read_bytes()
        vad_bytes = (self.root / "models" / "silero_vad.onnx").read_bytes()
        self.lid = lib.tinylid_load(lid_bytes, len(lid_bytes))
        if not self.lid or lib.tinylid_set_vad(self.lid, vad_bytes, len(vad_bytes)) != 0:
            raise RuntimeError("언어 판별 모델 로드 실패")

    def detect(self, audio: Any) -> Optional[str]:
        """말소리가 충분하고 확실할 때만 언어 코드를 돌려준다."""
        speech = numpy.empty(len(audio), dtype=numpy.float32)
        count = self.lib.tinylid_speech(
            self.lid, audio.ctypes.data_as(FLOAT_POINTER), len(audio), speech.ctypes.data_as(FLOAT_POINTER)
        )
        if count < LID_MIN_SPEECH:
            return None
        language = ctypes.create_string_buffer(32)
        probability = ctypes.c_float(0.0)
        status = self.lib.tinylid_detect(
            self.lid, speech.ctypes.data_as(FLOAT_POINTER), int(count), ",".join(MODEL_FILES).encode(),
            language, 32, ctypes.byref(probability),
        )
        if status != 1 or probability.value < LID_MIN_PROB:
            return None
        return language.value.decode()

    def model(self, language: str) -> Any:
        with self.lock:
            if language not in self.models:
                models = self.root / "models"
                error = ctypes.create_string_buffer(512)
                started = time.monotonic()
                model = self.lib.tinyasr_load_file(
                    os.fsencode(models / MODEL_FILES[language]), os.fsencode(models / "silero_vad.onnx"), error, 512
                )
                if not model:
                    raise RuntimeError("모델 로드 실패: " + error.value.decode("utf-8", "replace"))
                self.lib.tinyasr_set_threads(model, env_int("LIVE_THREADS", 2))
                self.models[language] = model
                log.info("모델 %s 로딩 %.1f초", language, time.monotonic() - started)
            return self.models[language]


class Caption:
    """녹음 하나의 자막 상태."""

    def __init__(self, library: Library, language: str, auto: bool, key: str = "") -> None:
        self.library = library
        self.lib = library.lib
        self.auto = auto
        self.language = language
        self.lock = threading.Lock()
        self.used = time.monotonic()
        self.last_seq = -1
        self.last_reply: dict = {"lines": [], "partial": ""}
        self.history = numpy.zeros(0, dtype=numpy.float32)  # 최근 소리 (언어 판별·다시 받아쓰기용)
        self.received = 0  # 지금까지 받은 샘플 수
        self.session_start = 0  # 지금 세션이 시작된 위치(샘플)
        self.next_check = LID_STEP
        self.candidate: Optional[str] = None
        self.candidate_from = 0
        self.handle: Optional[int] = None
        self.path = CAPTION_DIR / f"{int(key)}.jsonl" if key else None
        self.started_at: Optional[float] = None  # 이 녹음의 첫 소리 시각(벽시계)
        self.partial_text = ""  # 아직 말하는 중인 글자
        self.shift = 0.0  # 받은 소리 위치 → 녹음 시작 기준 시각으로 옮길 때 더하는 값(초)
        self._open(language)

    def _sync(self, seconds: float) -> None:
        """자막을 껐다 켜거나 연결이 끊겼어도 녹음 시작 기준 시각이 맞게 한다."""
        if self.path is None:
            return
        now = time.time()
        if self.started_at is None:
            try:
                with open(self.path, encoding="utf-8") as file:
                    self.started_at = float(json.loads(file.readline())["t0"])
            except (OSError, ValueError, KeyError, TypeError):
                self.started_at = now - seconds
                self._write([{"t0": self.started_at}])
        position = self.received / SAMPLE_RATE + self.shift
        actual = now - self.started_at - seconds
        if actual - position > 3.0:
            self.shift += actual - position

    def _write(self, rows: list[dict]) -> None:
        if self.path is None or not rows:
            return
        try:
            self.path.parent.mkdir(exist_ok=True)
            with open(self.path, "a", encoding="utf-8") as file:
                for row in rows:
                    file.write(json.dumps(row, ensure_ascii=False) + "\n")
        except OSError as error:
            log.warning("자막 저장 실패: %s", error)

    def _open(self, language: str) -> None:
        model = self.library.model(language)
        error = ctypes.create_string_buffer(512)
        self.handle = self.lib.tinyasr_session_new(model, language.encode(), None, 0, 0, error, 512)
        if not self.handle:
            raise RuntimeError("자막 세션 시작 실패: " + error.value.decode("utf-8", "replace"))
        self.language = language
        self.partial_text = ""
        hotwords = os.getenv("WHISPER_HOTWORDS", "").strip()
        if hotwords and language == "ko" and os.getenv("TINYASR_HOTWORDS", "1").strip() != "0":
            self.lib.tinyasr_session_set_context(self.handle, None, hotwords.encode("utf-8"), None, 0.0)

    def _feed(self, audio: Any) -> dict:
        audio = numpy.ascontiguousarray(audio)
        return self._reply(
            self.lib.tinyasr_session_push(self.handle, audio.ctypes.data_as(FLOAT_POINTER), len(audio))
        )

    def _switch_target(self) -> Optional[str]:
        """말하는 언어가 바뀐 게 확실하면 새 언어를 돌려준다."""
        if not self.auto or self.received < self.next_check:
            return None
        self.next_check = self.received + LID_STEP
        detected = self.library.detect(numpy.ascontiguousarray(self.history[-LID_WINDOW:]))
        if detected is None:
            return None
        if detected == self.language:
            self.candidate = None
            return None
        if detected != self.candidate:
            self.candidate = detected
            self.candidate_from = max(self.session_start, self.received - LID_WINDOW)
            return None
        return detected

    def _switch(self, language: str) -> dict:
        """바뀐 지점(그 부근에서 가장 조용한 곳)부터 새 언어 모델로 다시 받아쓴다."""
        begin = self.received - len(self.history)
        first = max(0, self.candidate_from - begin)
        frame = SAMPLE_RATE // 20
        count = (min(len(self.history), first + LID_WINDOW) - first) // frame
        cut = first
        if count > 0 and begin + first > 0:
            block = self.history[first:first + count * frame].reshape(count, frame)
            energy = numpy.convolve((block ** 2).mean(axis=1), numpy.ones(5) / 5, mode="same")
            cut = first + int(energy.argmin()) * frame
        limit = (begin + cut - self.session_start) / SAMPLE_RATE
        raw = self.lib.tinyasr_session_finish(self.handle)
        kept = self._reply(raw, before=limit)["lines"]
        self.lib.tinyasr_session_free(self.handle)
        self.handle = None
        log.info("자막 언어 변경: %s -> %s", self.language, language)
        self._open(language)
        self.session_start = begin + cut
        self.candidate = None
        reply = self._feed(self.history[cut:])
        return {"lines": kept + reply["lines"], "partial": reply["partial"]}

    def _reply(self, raw: Optional[bytes], before: Optional[float] = None) -> dict:
        lines: list[str] = []
        partial = self.partial_text  # 새 소식이 없으면 직전 글자를 그대로 둔다
        for event in json.loads(raw.decode("utf-8")) if raw else []:
            if event["type"] == "commit":
                words = [w for w in event["words"] if before is None or w["start"] < before]
                line = join_words(words)
                if line:
                    lines.append(line)
                    base = self.session_start / SAMPLE_RATE + self.shift
                    self._write([{"start": round(base + words[0]["start"], 2), "end": round(base + words[-1]["end"], 2),
                                  "lang": self.language, "text": line}])
                partial = ""
            elif event["type"] == "partial":
                partial = join_words(event.get("open", []) + event.get("tail", []))
        self.partial_text = partial
        return {"lines": lines, "partial": partial}

    def push(self, pcm: bytes, seq: int) -> dict:
        with self.lock:
            self.used = time.monotonic()
            if self.handle is None:
                return {"lines": [], "partial": ""}
            if seq == self.last_seq:
                return self.last_reply  # 응답을 못 받아 다시 보낸 소리: 두 번 받아쓰지 않는다
            reply = {"lines": [], "partial": self.last_reply["partial"]}
            if pcm:
                audio = numpy.frombuffer(pcm, dtype="<i2").astype(numpy.float32) / 32768.0
                self._sync(len(audio) / SAMPLE_RATE)
                self.history = numpy.concatenate([self.history, audio])[-LID_HISTORY:]
                self.received += len(audio)
                reply = self._feed(audio)
                target = self._switch_target()
                if target is not None:
                    switched = self._switch(target)
                    reply = {"lines": reply["lines"] + switched["lines"], "partial": switched["partial"]}
            self.last_seq = seq
            self.last_reply = reply
            self.used = time.monotonic()
            return reply

    def finish(self) -> dict:
        with self.lock:
            if self.handle is None:
                return {"lines": [], "partial": ""}
            reply = self._reply(self.lib.tinyasr_session_finish(self.handle))
            self.lib.tinyasr_session_free(self.handle)
            self.handle = None
            return reply


class Captions:
    def __init__(self, library: Library) -> None:
        self.library = library
        self.items: dict[str, Caption] = {}
        self.lock = threading.Lock()

    def get(self, key: str, language: str) -> Optional[Caption]:
        with self.lock:
            caption = self.items.get(key)
            if caption is None:
                if len(self.items) >= env_int("LIVE_MAX_SESSIONS", 3):
                    return None
                # 한국어로 시작하되, 일본어·영어가 들리면 바꾼다. 일본어·영어를 직접 고른 녹음은 그 언어로 고정.
                caption = Caption(self.library, language, auto=language == "ko", key=key)
                self.items[key] = caption
                log.info("녹음 %s 자막 시작 (%s)", key, language)
            return caption

    def end(self, key: str) -> Optional[Caption]:
        with self.lock:
            return self.items.pop(key, None)

    def sweep(self) -> None:
        cleaned = 0.0
        while True:
            time.sleep(15)
            if time.time() - cleaned > 3600:
                cleaned = time.time()
                for path in CAPTION_DIR.glob("*.jsonl"):
                    if cleaned - path.stat().st_mtime > CAPTION_KEEP_SEC:
                        path.unlink(missing_ok=True)
            now = time.monotonic()
            with self.lock:
                stale = [key for key, item in self.items.items() if now - item.used > IDLE_SECONDS]
                removed = [(key, self.items.pop(key)) for key in stale]
            for key, item in removed:
                item.finish()
                log.info("녹음 %s 자막 정리 (소리가 끊김)", key)


class TranslatorBox:
    """번역기는 처음 누를 때 켠다. 설치가 안 됐어도 자막은 그대로 돈다."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.item: Optional[translate_engine.Translator] = None

    def get(self) -> translate_engine.Translator:
        with self.lock:
            if self.item is None:
                self.item = translate_engine.Translator()
            return self.item


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 60
    captions: Captions
    key: str
    translators = TranslatorBox()

    def log_message(self, format: str, *args: Any) -> None:
        return

    def send(self, status: int, body: dict) -> None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self) -> None:
        if self.path == "/health":
            self.send(200, {"ok": True})
        else:
            self.send(404, {"error": "없는 주소"})

    def translate(self, body: bytes) -> None:
        try:
            request = translate_engine.parse_request(json.loads(body))
        except ValueError:
            request = None
        if request is None:
            self.send(400, {"error": "잘못된 번역 요청"})
            return
        source, target, texts = request
        try:
            translator = self.translators.get()
            self.send(200, {"texts": [translator.translate(text, source, target) for text in texts]})
        except ConnectionError:
            self.close_connection = True
        except OSError as error:
            log.error("번역기를 켜지 못함: %s", error)
            self.send(501, {"error": "번역기가 설치되지 않음"})
        except Exception as error:  # noqa: BLE001 - 번역이 실패해도 자막은 계속 돈다
            log.exception("번역 실패")
            self.send(500, {"error": f"{type(error).__name__}: {error}"})

    def do_POST(self) -> None:
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            length = -1
        if length < 0 or length > MAX_BODY_BYTES:
            self.close_connection = True
            self.send(413, {"error": "본문 크기가 올바르지 않음"})
            return
        body = self.rfile.read(length)
        if not hmac.compare_digest(self.headers.get("X-Worker-Key", "").encode("utf-8"), self.key.encode("utf-8")):
            self.send(401, {"error": "키가 다름"})
            return
        if self.path == "/translate":
            self.translate(body)
            return
        match = PATH_RE.match(self.path)
        if match is None or len(body) % 2:
            self.send(404 if match is None else 400, {"error": "잘못된 요청"})
            return
        recording, ending = match.group(1), match.group(2) is not None
        language = self.headers.get("X-Language", "").strip().lower()
        if language not in MODEL_FILES:
            language = "ko"
        try:
            seq = int(self.headers.get("X-Seq", "0"))
        except ValueError:
            seq = 0
        try:
            if ending:
                caption = self.captions.end(recording)
                if caption is None:
                    self.send(200, {"lines": [], "partial": ""})
                    return
                reply = caption.push(body, seq) if body else {"lines": [], "partial": ""}
                last = caption.finish()
                log.info("녹음 %s 자막 종료", recording)
                self.send(200, {"lines": reply["lines"] + last["lines"], "partial": ""})
                return
            caption = self.captions.get(recording, language)
            if caption is None:
                self.send(429, {"error": "동시에 쓸 수 있는 자막 수를 넘음"})
                return
            self.send(200, caption.push(body, seq))
        except ConnectionError:
            self.close_connection = True
        except Exception as error:  # noqa: BLE001 - 한 요청이 실패해도 서버는 계속 돈다
            log.exception("녹음 %s 자막 처리 실패", recording)
            self.send(500, {"error": f"{type(error).__name__}: {error}"})


def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stdout)
    load_dotenv(Path(__file__).resolve().parent / ".env")
    key = os.getenv("WORKER_KEY", "").strip()
    if not key:
        log.error("WORKER_KEY가 비어 있습니다")
        return 1
    library = Library()
    library.model("ko")
    Handler.captions = Captions(library)
    Handler.key = key
    threading.Thread(target=Handler.captions.sweep, daemon=True).start()
    host = os.getenv("LIVE_HOST", "").strip() or "127.0.0.1"
    port = env_int("LIVE_PORT", 8093)
    server = ThreadingHTTPServer((host, port), Handler)
    server.daemon_threads = True
    log.info("실시간 자막 서버 시작: %s:%d", host, port)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
