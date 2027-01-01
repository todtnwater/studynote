"""StudyNote 실시간 자막 번역기 (TinyTranslate, CPU만 사용). live_server.py가 부른다.

한국어·일본어·영어 사이를 번역한다. 언어 조합은 처음 쓸 때 한 번만 읽어 둔다.
번역 결과는 화면에만 보여주고 저장하지 않는다.
"""

from __future__ import annotations

import ctypes
import logging
import os
import threading
import time
from collections import OrderedDict
from pathlib import Path
from typing import Any, Optional

log = logging.getLogger("studynote.translate")

LANGUAGES = ("ko", "ja", "en")
MAX_TEXTS = 20
MAX_TEXT_CHARS = 600
CACHE_SIZE = 2000


class Translator:
    def __init__(self) -> None:
        self.root = Path(os.getenv("TINYTRANSLATE_DIR", "").strip() or Path.home() / "tinytranslate")
        lib = ctypes.CDLL(str(self.root / "target" / "release" / "libtinytranslate.so"))
        pointer = ctypes.c_void_p
        size = ctypes.c_size_t
        text = ctypes.c_char_p
        signatures = {
            "tinytranslate_core_load_file": ([text, text, size], pointer),
            "tinytranslate_load_file": ([pointer, text, text, text, text, text, size], pointer),
            "tinytranslate_set_threads": ([pointer, ctypes.c_uint32], None),
            "tinytranslate_translate": (
                [pointer, text, size, ctypes.c_int, ctypes.c_uint32, ctypes.c_uint16, pointer], pointer),
            "tinytranslate_string_free": ([pointer], None),
        }
        for name, (arguments, result) in signatures.items():
            function = getattr(lib, name)
            function.argtypes = arguments
            function.restype = result
        self.lib = lib
        self.pairs: dict[tuple[str, str], Any] = {}
        self.cache: OrderedDict[tuple[str, str, str], str] = OrderedDict()
        self.lock = threading.Lock()
        error = ctypes.create_string_buffer(512)
        self.core = lib.tinytranslate_core_load_file(self._pack("core"), error, 512)
        if not self.core:
            raise RuntimeError("번역 모델 로드 실패: " + error.value.decode("utf-8", "replace"))

    def _pack(self, name: str) -> bytes:
        return os.fsencode(self.root / "models" / f"{name}.ttpack")

    def _pair(self, source: str, target: str) -> Any:
        pair = self.pairs.get((source, target))
        if pair is None:
            started = time.monotonic()
            error = ctypes.create_string_buffer(512)
            pair = self.lib.tinytranslate_load_file(
                self.core, self._pack(source), self._pack(source + "_in"),
                self._pack(target), self._pack(target + "_out"), error, 512,
            )
            if not pair:
                raise RuntimeError("번역 모델 로드 실패: " + error.value.decode("utf-8", "replace"))
            self.lib.tinytranslate_set_threads(pair, 2)
            self.pairs[(source, target)] = pair
            log.info("번역 %s -> %s 준비 %.1f초", source, target, time.monotonic() - started)
        return pair

    def translate(self, text: str, source: str, target: str) -> str:
        text = " ".join(text.replace("\0", " ").split())[:MAX_TEXT_CHARS]
        if not text or source == target:
            return text
        key = (source, target, text)
        with self.lock:  # 자막 받아쓰기가 밀리지 않게 번역은 한 번에 한 줄씩만
            if key in self.cache:
                self.cache.move_to_end(key)
                return self.cache[key]
            result = self.lib.tinytranslate_translate(
                self._pair(source, target), text.encode("utf-8"), 0, 0, 0, 0, None)
            if not result:
                raise RuntimeError("번역 실패")
            try:
                translated = ctypes.string_at(result).decode("utf-8", "replace").strip()
            finally:
                self.lib.tinytranslate_string_free(result)
            self.cache[key] = translated
            while len(self.cache) > CACHE_SIZE:
                self.cache.popitem(last=False)
            return translated


def parse_request(body: Any) -> Optional[tuple[str, str, list[str]]]:
    """요청이 올바르면 (들린 언어, 번역할 언어, 줄 목록)을 돌려준다."""
    if not isinstance(body, dict):
        return None
    source, target, texts = body.get("source"), body.get("target"), body.get("texts")
    if source not in LANGUAGES or target not in LANGUAGES or source == target:
        return None
    if not isinstance(texts, list) or not 0 < len(texts) <= MAX_TEXTS:
        return None
    if not all(isinstance(text, str) for text in texts):
        return None
    return source, target, texts
