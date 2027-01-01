"""요약하기 전에 받아쓰기의 깨진 전문 용어를 고친다 (worker.py가 부름).

LLM에게 전문을 다시 쓰게 하지 않는다. "틀린 표기 → 맞는 표기" 목록만 받고, 바꾸는 일은 이 코드가 한다.
LLM이 꺼져 있거나 답이 이상하면 아무것도 바꾸지 않고 넘어간다.
"""

from __future__ import annotations

import json
import logging
import os
import re
from typing import Any, Callable

import requests

log = logging.getLogger("studynote.worker")

GROUP_CHARS = 5000
MAX_PAIRS = 40
TIMEOUT_SEC = 300

PROMPT = """아래는 강의 녹음을 음성 인식으로 받아쓴 글이다. 전문 용어, 코드, 제품 이름이 소리 나는 대로 잘못 적힌 곳이 있다.
문맥으로 볼 때 확실히 잘못 적힌 표기만 찾아서 맞는 표기를 적어라.

규칙
- "wrong"은 글에 적힌 그대로 옮긴다. 조사는 빼고 단어만 적는다.
- "right"는 원래 용어만 짧게 적는다.
- 확실하지 않으면 넣지 않는다. 일반 단어, 말투, 띄어쓰기, 숫자는 고치지 않는다.
- 이미 맞는 표기는 넣지 않는다.
- 설명 없이 JSON 배열만 출력한다. 고칠 것이 없으면 [] 를 출력한다.

예시: [{"wrong": "논파이", "right": "numpy"}, {"wrong": "쿠버네틱스", "right": "쿠버네티스"}]
%s
받아쓴 글:
%s"""


def _enabled() -> bool:
    return os.getenv("TERM_FIX", "1").strip().lower() not in ("0", "false", "no", "off")


def _ask(text: str) -> list[dict]:
    url = (os.getenv("TERM_FIX_URL", "").strip() or "http://127.0.0.1:8081").rstrip("/")
    words = os.getenv("WHISPER_HOTWORDS", "").strip()
    hint = f"\n이 강의에 나올 수 있는 용어: {words}\n" if words else ""
    response = requests.post(
        f"{url}/v1/chat/completions",
        json={
            "model": os.getenv("TERM_FIX_MODEL", "").strip() or "qwen4",
            "messages": [{"role": "user", "content": PROMPT % (hint, text)}],
            "max_tokens": 1500,
            "temperature": 0.1,
        },
        timeout=(10, TIMEOUT_SEC),
    )
    response.raise_for_status()
    answer = response.json()["choices"][0]["message"]["content"] or ""
    found = re.search(r"\[.*\]", answer, flags=re.S)
    pairs = json.loads(found.group(0)) if found else []
    return pairs if isinstance(pairs, list) else []


def _usable(pair: Any, text: str) -> bool:
    if not isinstance(pair, dict):
        return False
    wrong, right = pair.get("wrong"), pair.get("right")
    if not isinstance(wrong, str) or not isinstance(right, str):
        return False
    wrong, right = wrong.strip(), right.strip()
    if len(wrong) < 2 or not right or wrong == right or len(wrong) > 30 or len(right) > 30:
        return False
    if "\n" in wrong + right or wrong not in text:
        return False
    # 숫자가 달라지는 교정은 막는다 (값이 바뀌면 뜻이 달라진다)
    return re.findall(r"\d+", wrong) == re.findall(r"\d+", right)


def apply_pairs(text: str, pairs: list) -> tuple[str, list[str]]:
    """긴 표기부터 한 번에 바꾼다. 다른 단어의 중간은 건드리지 않는다."""
    table: dict[str, str] = {}
    for pair in pairs[:MAX_PAIRS]:
        if _usable(pair, text):
            table.setdefault(pair["wrong"].strip(), pair["right"].strip())
    if not table:
        return text, []
    options = "|".join(re.escape(wrong) for wrong in sorted(table, key=len, reverse=True))
    used: set[str] = set()

    def replace(found: re.Match) -> str:
        wrong = found.group(0)
        # 영어·숫자로 끝나는 표기는 뒤에 영어·숫자가 이어지면 다른 단어다 (touch → touchpad)
        following = text[found.end():found.end() + 1]
        if re.match(r"[0-9A-Za-z_]", wrong[-1]) and re.match(r"[0-9A-Za-z_]", following):
            return wrong
        used.add(wrong)
        return table[wrong]

    fixed = re.sub(rf"(?<![0-9A-Za-z_가-힣ぁ-んァ-ヶ一-龥])(?:{options})", replace, text)
    return fixed, [f"{wrong}→{table[wrong]}" for wrong in table if wrong in used]


def fix_chunks(chunks: list, should_abort: Callable[[], bool]) -> list:
    """조각들의 글을 고친 새 목록. 실패한 묶음은 원래 글 그대로 둔다."""
    if not _enabled():
        return chunks
    result = [dict(chunk) for chunk in chunks]
    groups: list[list[dict]] = []
    size = 0
    for chunk in result:
        length = len(chunk.get("text") or "")
        if not groups or size + length > GROUP_CHARS:
            groups.append([])
            size = 0
        groups[-1].append(chunk)
        size += length
    total: list[str] = []
    for group in groups:
        if should_abort():
            return result
        text = "\n".join(chunk.get("text") or "" for chunk in group)
        if len(text.strip()) < 50:
            continue
        try:
            pairs = _ask(text)
        except (requests.RequestException, ValueError, KeyError, IndexError, TypeError) as error:
            log.warning("용어 교정 건너뜀: %s: %s", type(error).__name__, error)
            continue
        for chunk in group:
            chunk["text"], used = apply_pairs(chunk.get("text") or "", pairs)
            total.extend(used)
    unique = list(dict.fromkeys(total))
    log.info("용어 교정 %d가지: %s", len(unique), ", ".join(unique[:30]) or "없음")
    return result
