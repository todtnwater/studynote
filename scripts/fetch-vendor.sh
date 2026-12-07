#!/usr/bin/env bash
# Toast UI 에디터 파일을 사이트 안(static/vendor/toastui)에 받아둔다.
# 외부 CDN 대신 우리 서버에서 내려주면 CSP를 'self'로 좁힐 수 있다.
# 이미 받아둔 파일은 건너뛴다. 프로젝트 폴더에서 실행: bash scripts/fetch-vendor.sh
set -euo pipefail

cd "$(dirname "$0")/.."
DEST="src/main/resources/static/vendor/toastui"
mkdir -p "$DEST"

fetch() {
  local url="$1" out="$DEST/$2"
  if [ -s "$out" ]; then
    echo "있음: $out"
    return
  fi
  echo "받는 중: $url"
  curl -fsSL --retry 3 -o "$out.tmp" "$url"
  mv "$out.tmp" "$out"
}

fetch https://uicdn.toast.com/editor/3.2.2/toastui-editor-all.min.js toastui-editor-all.min.js
fetch https://uicdn.toast.com/editor/3.2.2/toastui-editor.min.css toastui-editor.min.css
fetch https://cdn.jsdelivr.net/npm/@toast-ui/editor@3.2.2/dist/theme/toastui-editor-dark.css toastui-editor-dark.css
fetch https://cdn.jsdelivr.net/npm/@toast-ui/editor@3.2.2/dist/i18n/ko-kr.js ko-kr.js

ls -l "$DEST"
