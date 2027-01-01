"""StudyNote 워커용 TinyASR 받아쓰기.

한국어·일본어·영어를 모두 처리한다. 최대 8초씩 언어를 판별해서 구간마다 맞는 모델로 받아쓴다.
GPU를 비워두려고 Whisper로 넘기지 않는다 (TINYASR_ENABLED=0 이면 전부 Whisper).

.env 설정
  TINYASR_ENABLED   1이면 사용, 0이면 전부 Whisper
  TINYASR_DIR       TinyASR 위치
  TINYASR_THREADS   CPU 스레드 수
  TINYASR_HOTWORDS  1이면 WHISPER_HOTWORDS를 용어 힌트로 사용
  WHISPER_FALLBACK  1이면 TinyASR이 실패할 때 Whisper(GPU)로 넘김. 기본 0
"""

from __future__ import annotations

import ctypes
import json
import logging
import os
import re
import time
from pathlib import Path
from typing import Any, Callable, Optional

log = logging.getLogger("studynote.worker")

SAMPLE_RATE = 16000
DEFAULT_LANGUAGE = "ko"
MODEL_FILES = {"ko": "ko.tzf", "ja": "ja.tzf", "en": "en-ru-uk.tzf"}
LID_CANDIDATES = b"ko,ja,en"
PIECE_SEC = 8.0
LID_MIN_PROB = 0.6
LID_SURE_PROB = 0.95
MIN_SPEECH_SEC = 3.0
MIN_CHARS_PER_SPEECH_SEC = 1.5
SENTENCE_GAP_SEC = 1.5
FLOAT_POINTER = ctypes.POINTER(ctypes.c_float)

_engine: Optional["Engine"] = None


def _enabled() -> bool:
    return os.getenv("TINYASR_ENABLED", "1").strip().lower() not in ("0", "false", "no", "off")


def _whisper_allowed() -> bool:
    return os.getenv("WHISPER_FALLBACK", "0").strip().lower() in ("1", "true", "yes", "on")


def _hotwords_enabled() -> bool:
    return os.getenv("TINYASR_HOTWORDS", "1").strip().lower() not in ("0", "false", "no", "off")


def _threads() -> int:
    try:
        return max(1, int(os.getenv("TINYASR_THREADS", "4")))
    except ValueError:
        return 4


class Engine:
    def __init__(self) -> None:
        root = Path(os.getenv("TINYASR_DIR", "").strip() or Path.home() / "tinyasr")
        models = root / "models"
        lib = ctypes.CDLL(str(root / "target" / "release" / "libtinyasr.so"))
        pointer = ctypes.c_void_p
        size = ctypes.c_size_t
        text = ctypes.c_char_p
        signatures = {
            "tinyasr_load_file": ([text, text, text, size], pointer),
            "tinyasr_set_threads": ([pointer, ctypes.c_uint32], None),
            "tinyasr_file_new": ([pointer, text, ctypes.c_uint32, text, size], pointer),
            "tinyasr_file_set_context": ([pointer, text, text, text, ctypes.c_float], None),
            "tinyasr_file_push": ([pointer, FLOAT_POINTER, size], None),
            "tinyasr_file_finish": ([pointer], None),
            "tinyasr_file_next": ([pointer], text),
            "tinyasr_file_free": ([pointer], None),
            "tinylid_load": ([text, size], pointer),
            "tinylid_set_vad": ([pointer, text, size], ctypes.c_int32),
            "tinylid_set_threads": ([pointer, ctypes.c_uint32], None),
            "tinylid_detect": ([pointer, FLOAT_POINTER, size, text, text, size, FLOAT_POINTER], ctypes.c_int32),
            "tinylid_speech": ([pointer, FLOAT_POINTER, size, FLOAT_POINTER], ctypes.c_int64),
        }
        for name, (arguments, result) in signatures.items():
            function = getattr(lib, name)
            function.argtypes = arguments
            function.restype = result
        self.lib = lib

        self.models_dir = models
        self.models: dict[str, Any] = {}
        self.model(DEFAULT_LANGUAGE)

        vad_path = models / "silero_vad.onnx"
        lid_bytes = (models / "tinylid.bin").read_bytes()
        vad_bytes = vad_path.read_bytes()
        self.lid = lib.tinylid_load(lid_bytes, len(lid_bytes))
        if not self.lid:
            raise RuntimeError("언어 판별 모델 로드 실패")
        lib.tinylid_set_threads(self.lid, _threads())
        if lib.tinylid_set_vad(self.lid, vad_bytes, len(vad_bytes)) != 0:
            raise RuntimeError("언어 판별 모델에 VAD 연결 실패")

    def speech_seconds(self, audio: Any) -> float:
        import numpy

        buffer = numpy.empty(len(audio), dtype=numpy.float32)
        count = self.lib.tinylid_speech(
            self.lid, audio.ctypes.data_as(FLOAT_POINTER), len(audio), buffer.ctypes.data_as(FLOAT_POINTER)
        )
        return max(0, int(count)) / SAMPLE_RATE

    def model(self, language: str) -> Any:
        if language not in self.models:
            error = ctypes.create_string_buffer(512)
            model = self.lib.tinyasr_load_file(
                os.fsencode(self.models_dir / MODEL_FILES[language]),
                os.fsencode(self.models_dir / "silero_vad.onnx"), error, 512,
            )
            if not model:
                raise RuntimeError("TinyASR 모델 로드 실패: " + error.value.decode("utf-8", "replace"))
            self.lib.tinyasr_set_threads(model, _threads())
            self.models[language] = model
        return self.models[language]

    def detect(self, audio: Any) -> tuple[Optional[str], float]:
        language = ctypes.create_string_buffer(32)
        probability = ctypes.c_float(0.0)
        status = self.lib.tinylid_detect(
            self.lid, audio.ctypes.data_as(FLOAT_POINTER), len(audio), LID_CANDIDATES,
            language, 32, ctypes.byref(probability),
        )
        return (language.value.decode(), float(probability.value)) if status == 1 else (None, 0.0)

    def parts(self, audio: Any, base: str) -> list[tuple[int, int, str]]:
        """조용한 지점에서 최대 8초씩 잘라 언어를 판별하고, 같은 언어끼리 이어 붙인다."""
        import numpy

        longest = int(PIECE_SEC * SAMPLE_RATE)
        frame = SAMPLE_RATE // 50
        pieces: list[list] = []
        begin = 0
        while begin < len(audio):
            end = len(audio)
            if end - begin > longest:
                low = begin + longest // 2
                count = (begin + longest - low) // frame
                energy = (audio[low:low + count * frame].reshape(count, frame) ** 2).mean(axis=1)
                end = low + int(numpy.convolve(energy, numpy.ones(10) / 10, mode="same").argmin()) * frame
            language, probability = self.detect(audio[begin:end])
            if language is not None and probability < LID_MIN_PROB:
                language = None
            pieces.append([begin, end, language, probability])
            begin = end
        known = [piece for piece in pieces if piece[2] is not None]
        for before, piece, after in zip(known, known[1:], known[2:]):
            # 앞뒤가 같은 언어인데 혼자만 애매하게 다르면 잘못 판별한 것으로 본다
            if before[2] == after[2] != piece[2] and piece[3] < LID_SURE_PROB:
                piece[2] = before[2]
        current = known[0][2] if known else base
        merged: list[tuple[int, int, str]] = []
        for start, end, language, _ in pieces:
            current = language or current
            if merged and merged[-1][2] == current:
                merged[-1] = (merged[-1][0], end, current)
            else:
                merged.append((start, end, current))
        return merged

    def words(
        self, audio: Any, hotwords: Optional[str], should_abort: Callable[[], bool], aborted: type,
        language: str = DEFAULT_LANGUAGE, offset: float = 0.0,
    ) -> list[dict]:
        error = ctypes.create_string_buffer(512)
        handle = self.lib.tinyasr_file_new(self.model(language), language.encode(), 0, error, 512)
        if not handle:
            raise RuntimeError("TinyASR 실행 실패: " + error.value.decode("utf-8", "replace"))
        result: list[dict] = []
        try:
            if hotwords and language == DEFAULT_LANGUAGE:
                self.lib.tinyasr_file_set_context(handle, None, hotwords.encode("utf-8"), None, 0.0)

            def drain() -> None:
                while True:
                    if should_abort():
                        raise aborted("받아쓰기 중단")
                    piece = self.lib.tinyasr_file_next(handle)
                    if piece is None:
                        return
                    result.extend(json.loads(piece.decode("utf-8")))

            step = 10 * SAMPLE_RATE
            for begin in range(0, len(audio), step):
                piece = audio[begin:begin + step]
                self.lib.tinyasr_file_push(handle, piece.ctypes.data_as(FLOAT_POINTER), len(piece))
                drain()
            self.lib.tinyasr_file_finish(handle)
            drain()
        finally:
            self.lib.tinyasr_file_free(handle)
        for word in result:
            word["start"] += offset
            word["end"] += offset
        return result


def _lines(
    words: list[dict], cut_start: Optional[float], cut_end: Optional[float], spaced: bool = True
) -> list[str]:
    """겹침 구간을 잘라내고, 문장이 끝나거나 말이 끊긴 곳에서 줄을 바꾼다."""
    # 한국어는 글자 단위로 나오므로(join) 띄어쓰기 단위로 묶은 뒤 자른다. 안 그러면 경계에서 단어 중간이 잘린다.
    # 일본어(spaced=False)는 띄어쓰기가 없어 묶으면 문장 전체가 한 덩어리가 되므로 묶지 않는다.
    grouped: list[dict] = []
    for word in words:
        if spaced and grouped and word.get("join"):
            grouped[-1]["text"] += word["text"].strip()
            grouped[-1]["end"] = word["end"]
        else:
            grouped.append({"text": word["text"].strip(), "start": word["start"], "end": word["end"]})
    lines: list[str] = []
    current = ""
    previous_end: Optional[float] = None
    for word in grouped:
        start = float(word["start"])
        if cut_start is not None and start < cut_start:
            continue
        if cut_end is not None and start >= cut_end:
            continue
        ended = current.endswith((".", "?", "!", "。", "？", "！"))
        paused = previous_end is not None and start - previous_end >= SENTENCE_GAP_SEC
        if current and (ended or paused):
            lines.append(current)
            current = ""
        current += (" " if current and spaced else "") + word["text"]
        previous_end = float(word["end"])
    if current:
        lines.append(current)
    if not spaced:
        # "。." 처럼 겹친 마침표를 정리하고 문장마다 줄을 바꾼다
        lines = [re.sub(r"([。？！])[.?!]+", r"\1", line) for line in lines]
        lines = [part.strip() for line in lines for part in re.split(r"(?<=[。？！])", line)]
        lines = [line for line in lines if any(character.isalnum() for character in line)]
    return lines


def _count(words: list[dict]) -> int:
    return sum(1 for word in words for character in word["text"] if character.isalnum())


def get_engine() -> Engine:
    global _engine
    if _engine is None:
        started = time.monotonic()
        _engine = Engine()
        log.info("TinyASR 로딩 완료 (%.1f초, CPU %d스레드)", time.monotonic() - started, _threads())
    return _engine


def try_transcribe(
    audio: Any,
    language: Optional[str],
    should_abort: Callable[[], bool],
    aborted: type,
    silent_marker: str,
    hotwords: Optional[str] = None,
    lead_s: float = 0.0,
    tail_s: float = 0.0,
) -> Optional[tuple[str, Optional[str]]]:
    """(받아쓴 글, 가장 많이 나온 언어). Whisper가 처리해야 하면 None."""
    if not _enabled():
        return None
    language = (language or "").strip().lower()
    base = language if language in MODEL_FILES else DEFAULT_LANGUAGE
    try:
        import numpy

        audio = numpy.ascontiguousarray(audio, dtype=numpy.float32)
        engine = get_engine()
        started = time.monotonic()
        hints = hotwords if _hotwords_enabled() else None
        parts = engine.parts(audio, base)
        seconds: dict[str, float] = {}
        sections: list[list[dict]] = []
        codes: list[str] = []
        for begin, end, code in parts:
            seconds[code] = seconds.get(code, 0.0) + (end - begin) / SAMPLE_RATE
            section = engine.words(audio[begin:end], hints, should_abort, aborted, code, begin / SAMPLE_RATE)
            # 언어를 잘못 판별하면 모델이 그 말을 통째로 빼먹는다. 글자가 너무 적으면 다른 언어로 다시 받아써 본다.
            spoken = engine.speech_seconds(audio[begin:end])
            if spoken >= 1.0 and _count(section) < spoken * MIN_CHARS_PER_SPEECH_SEC:
                for other in MODEL_FILES:
                    if other == code:
                        continue
                    retry = engine.words(audio[begin:end], hints, should_abort, aborted, other, begin / SAMPLE_RATE)
                    if _count(retry) > max(_count(section), spoken * MIN_CHARS_PER_SPEECH_SEC):
                        log.info("TinyASR: %.0f초 부근을 %s 대신 %s로 다시 받아씀", begin / SAMPLE_RATE, code, other)
                        section, code = retry, other
            codes.append(code)
            sections.append(section)
        words = [word for section in sections for word in section]
        characters = _count(words)
        speech = engine.speech_seconds(audio)
        if speech >= MIN_SPEECH_SEC and characters < speech * MIN_CHARS_PER_SPEECH_SEC:
            log.warning("TinyASR: 말소리 %.0f초에 %d자뿐", speech, characters)
            if _whisper_allowed():
                return None
        lead_s = max(0.0, float(lead_s or 0.0))
        tail_s = max(0.0, float(tail_s or 0.0))
        cut_start = lead_s / 2 if lead_s > 0 else None
        cut_end = len(audio) / SAMPLE_RATE - tail_s / 2 if tail_s > 0 else None
        lines = [
            line
            for code, section in zip(codes, sections)
            for line in _lines(section, cut_start, cut_end, spaced=code != "ja")
        ]
        share = ", ".join(f"{code} {value:.0f}초" for code, value in seconds.items())
        log.info(
            "TinyASR로 받아씀: 말소리 %.0f초, %d자, %.1f초 걸림 (%s)",
            speech, characters, time.monotonic() - started, share,
        )
        main_language = max(seconds, key=lambda code: seconds[code]) if seconds else base
        return ("\n".join(lines) if lines else silent_marker), main_language
    except aborted:
        raise
    except Exception as error:  # noqa: BLE001 - TinyASR이 실패해도 Whisper로 계속 받아쓴다
        log.warning("TinyASR 실패: %s: %s", type(error).__name__, error)
        if _whisper_allowed():
            return None
        raise  # Whisper(GPU)를 쓰지 않고, 서버가 이 조각을 다시 맡기게 한다
