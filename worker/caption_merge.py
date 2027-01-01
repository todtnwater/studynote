"""실시간 자막과 정식 받아쓰기를 비교해서, 정식본에서 빠진 문장을 채운다 (worker.py가 부름).

자막은 live_server.py가 captions/<녹음번호>.jsonl 에 시각과 함께 적어둔다.
정식본이 항상 기준이다. 자막이 없거나, 맞춰볼 근거가 부족하거나, 오류가 나면 정식본을 그대로 돌려준다.
"""

from __future__ import annotations

import difflib
import json
import logging
import os
from pathlib import Path
from typing import Any

log = logging.getLogger("studynote.worker")

CAPTION_DIR = Path(__file__).resolve().parent / "captions"
TIME_SLACK_SEC = 10.0
MIN_SIMILARITY = 0.4
MIN_LINE_CHARS = 6
ANCHOR_CHARS = 5
JOIN_SIDE_CHARS = 5
JOIN_MAX_DIFF = 4


def _enabled() -> bool:
    return os.getenv("CAPTION_MERGE", "1").strip().lower() not in ("0", "false", "no", "off")


def _load(recording_id: Any, begin: float, end: float) -> list[str]:
    path = CAPTION_DIR / f"{int(recording_id)}.jsonl"
    if not path.is_file():
        return []
    rows = []
    for raw in path.read_text(encoding="utf-8").splitlines():
        try:
            row = json.loads(raw)
            if begin - TIME_SLACK_SEC <= float(row["start"]) < end + TIME_SLACK_SEC:
                rows.append((float(row["start"]), str(row["text"])))
        except (ValueError, KeyError, TypeError):
            continue
    rows.sort(key=lambda row: row[0])
    return [text for _, text in rows]


def _flatten(lines: list[str]) -> tuple[str, list[tuple[int, int]]]:
    """비교용 글자열과, 글자마다 (줄 번호, 줄 안 위치)."""
    characters: list[str] = []
    places: list[tuple[int, int]] = []
    for number, line in enumerate(lines):
        for position, character in enumerate(line):
            if character.isalnum():
                characters.append(character.lower())
                places.append((number, position))
    return "".join(characters), places


def merge_lines(final: list[str], captions: list[str]) -> tuple[list[str], int, int]:
    """(합친 줄, 채운 문장 수, 이어 붙인 곳 수)"""
    final_text, final_places = _flatten(final)
    caption_text, caption_places = _flatten(captions)
    if not final_text or not caption_text:
        return final, 0, 0
    matcher = difflib.SequenceMatcher(None, final_text, caption_text, autojunk=False)
    blocks = [block for block in matcher.get_matching_blocks() if block.size >= 2]
    matched = sum(block.size for block in blocks)
    if matched < MIN_SIMILARITY * min(len(final_text), len(caption_text)):
        return final, 0, 0

    # 1) 정식본에 자리가 비어 있는 자막 줄을 찾는다
    partner = [-1] * len(caption_text)
    for block in blocks:
        for step in range(block.size):
            partner[block.b + step] = block.a + step
    strong = [block for block in blocks if block.size >= ANCHOR_CHARS]
    inserts: dict[int, list[str]] = {}
    filled = 0
    position = 0
    for number, line in enumerate(captions):
        length = sum(1 for place in caption_places if place[0] == number)
        begin, position = position, position + length
        if length < MIN_LINE_CHARS:
            continue
        found = sum(1 for index in range(begin, position) if partner[index] >= 0)
        if found > 0.34 * length:
            continue
        before = [block for block in strong if block.b + block.size <= begin]
        after = [block for block in strong if block.b >= position]
        if not before or not after:
            continue  # 앞뒤로 확실히 맞는 곳이 없으면 넣을 자리를 믿을 수 없다
        left = before[-1].a + before[-1].size
        right = after[0].a
        caption_gap = after[0].b - (before[-1].b + before[-1].size)
        if right - left > caption_gap - 0.7 * length:
            continue  # 정식본에도 그 자리에 다른 글이 있다: 빠진 게 아니라 다르게 들은 것
        row = final_places[left - 1][0]
        inserts.setdefault(row, []).append(line.strip())
        filled += 1

    # 2) 정식본에서만 문장이 끊긴 곳을 자막대로 잇는다
    joined = 0
    result = list(final)
    for one, two in reversed(list(zip(blocks, blocks[1:]))):
        final_gap = two.a - (one.a + one.size)
        caption_gap = two.b - (one.b + one.size)
        if one.size < JOIN_SIDE_CHARS or two.size < JOIN_SIDE_CHARS or max(final_gap, caption_gap) > JOIN_MAX_DIFF:
            continue
        last, first = final_places[one.a + one.size - 1], final_places[two.a]
        caption_last, caption_first = caption_places[one.b + one.size - 1], caption_places[two.b]
        if first[0] != last[0] + 1 or caption_first[0] != caption_last[0] or last[0] in inserts:
            continue
        middle = captions[caption_last[0]][caption_last[1] + 1:caption_first[1]]
        if any(mark in middle for mark in ".。?？!！"):
            continue
        result[last[0]] = result[last[0]][:last[1] + 1] + middle + result[first[0]][first[1]:]
        del result[first[0]]
        inserts = {(row if row < first[0] else row - 1): lines for row, lines in inserts.items()}
        joined += 1

    output: list[str] = []
    for number, line in enumerate(result):
        output.append(line)
        output.extend(inserts.get(number, []))
    return output, filled, joined


def merge(text: str, payload: dict, duration: float, lead_s: float, tail_s: float, silent_marker: str) -> str:
    try:
        if not _enabled() or not payload.get("recordingId"):
            return text
        # 조각의 명목 시작은 offsetMs지만 소리는 겹침(lead)만큼 앞에서 시작한다
        begin = float(payload.get("offsetMs") or 0) / 1000
        captions = _load(payload["recordingId"], begin, begin + duration - lead_s - tail_s)
        if not captions:
            return text
        ours = 0 if text.strip() == silent_marker else len(_flatten([text])[0])
        theirs = len(_flatten(captions)[0])
        if theirs >= 30 and ours < 0.3 * theirs:
            log.warning("정식본 %d자, 자막 %d자: 정식본이 거의 비어 자막으로 대신함", ours, theirs)
            return "\n".join(captions)
        if ours == 0:
            return text
        lines, filled, joined = merge_lines(text.split("\n"), captions)
        log.info("자막 %d줄과 비교: 빠진 문장 %d개 채움, 끊긴 곳 %d군데 이음", len(captions), filled, joined)
        return "\n".join(lines)
    except Exception as error:  # noqa: BLE001 - 비교에 실패해도 정식본은 그대로 쓴다
        log.warning("자막 비교 실패, 정식본 그대로 사용: %s: %s", type(error).__name__, error)
        return text
