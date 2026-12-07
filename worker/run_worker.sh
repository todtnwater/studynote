#!/usr/bin/env bash
# StudyNote 워커 실행 (Ubuntu). 사용법: ./run_worker.sh  또는  ./run_worker.sh --self-test
set -euo pipefail

cd "$(dirname "$(readlink -f "$0")")"

PYTHON_BIN="${PYTHON_BIN:-python3}"

if [ ! -f ".env" ]; then
    echo "[경고] .env 파일이 없습니다. .env.example 을 복사해서 값을 채우세요:  cp .env.example .env"
fi

if [ ! -x ".venv/bin/python" ]; then
    echo "[설치] 가상환경(.venv) 생성 중..."
    "$PYTHON_BIN" -m venv .venv
fi

VENV_PY=".venv/bin/python"

if [ ! -f ".venv/.requirements.installed" ] || ! cmp -s requirements.txt .venv/.requirements.installed; then
    echo "[설치] 패키지 설치 중..."
    "$VENV_PY" -m pip install --upgrade pip
    "$VENV_PY" -m pip install -r requirements.txt
    cp requirements.txt .venv/.requirements.installed
fi

# pip로 설치한 NVIDIA 라이브러리(nvidia-cublas-cu12, nvidia-cudnn-cu12)가 있으면 경로 등록
CUDA_LIBS="$("$VENV_PY" - <<'PYEOF'
import os
paths = []
# nvidia.*.lib 은 __init__.py 없는 네임스페이스 패키지라 __file__ 이 None 이다. __path__ 를 쓴다.
for name in ("nvidia.cublas.lib", "nvidia.cudnn.lib"):
    try:
        mod = __import__(name, fromlist=["_"])
        paths.extend(str(p) for p in getattr(mod, "__path__", []))
    except ImportError:
        pass
print(":".join(paths))
PYEOF
)"
if [ -n "$CUDA_LIBS" ]; then
    export LD_LIBRARY_PATH="${CUDA_LIBS}${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
fi

export PYTHONUNBUFFERED=1
exec "$VENV_PY" worker.py "$@"
