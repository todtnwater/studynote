// 전역 녹음기: 5분 조각 녹음(조각끼리 10초 겹침), IndexedDB 업로드 큐(지수 백오프), 사이드바 미니 표시줄
import { api, ApiError, h, openDialog, toast, formatDuration, parseLocalIso, icon, canRecord, formatDateTime } from './api.js';
// >>> live-caption
import { startLiveCaption, stopLiveCaption } from './live-caption.js';
// <<< live-caption

const CHUNK_MS = 5 * 60 * 1000;
// 다음 조각 녹음기를 이 시간만큼 먼저 켜서 경계에서 잘리는 말을 양쪽 조각에 모두 담는다.
const OVERLAP_MS = 10 * 1000;
const MAX_OVERLAP_MS = 30 * 1000;
const MAX_MS = 9 * 60 * 60 * 1000;
const BASE_BACKOFF_MS = 2000;
const MAX_BACKOFF_MS = 10 * 60 * 1000;
const STOP_WAIT_MS = 15000;

const DB_NAME = 'studynote-recorder';
const DB_VERSION = 2;
const CHUNKS = 'chunks';
const ENDS = 'ends';
// 녹음 중인 조각을 15초마다 통째로 저장해 둔다. 탭이 갑자기 닫혀도 다음에 들어올 때 그때까지의 소리를 올린다.
const PARTIALS = 'partials';
const PARTIAL_SLICE_MS = 15000;
// 이보다 오래 갱신되지 않은 저장분만 '버려진 조각'으로 본다 (다른 탭에서 아직 녹음 중인 것을 건드리지 않도록)
const PARTIAL_STALE_MS = 90000;

const PREF_KEY = 'studynote.recorder.prefs';

const MIC_CONSTRAINTS = {
  audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: true },
};

const LANGUAGE_LABEL = { '': '자동 감지', ko: '한국어', ja: '日本語', en: 'English' };

// 조각 길이·겹침. 테스트에서만 window.__STUDYNOTE_CHUNK_MS / __STUDYNOTE_OVERLAP_MS로 줄일 수 있다(운영에서는 정의되지 않음).
function chunkTiming() {
  let chunkMs = CHUNK_MS;
  let overlapMs = OVERLAP_MS;
  const c = Number(window.__STUDYNOTE_CHUNK_MS);
  const o = Number(window.__STUDYNOTE_OVERLAP_MS);
  if (Number.isFinite(c) && c >= 1000) chunkMs = c;
  if (Number.isFinite(o) && o >= 0) overlapMs = o;
  overlapMs = Math.min(overlapMs, MAX_OVERLAP_MS, Math.floor(chunkMs / 2));
  return { chunkMs, overlapMs };
}

function overlapValue(v) {
  const n = Number(v);
  if (!Number.isFinite(n) || n <= 0) return 0;
  return Math.min(Math.round(n), MAX_OVERLAP_MS);
}

// ---------- 저장소 (IndexedDB, 실패 시 메모리) ----------

const memory = { [CHUNKS]: new Map(), [ENDS]: new Map(), [PARTIALS]: new Map() };
const KEY_PATH = { [CHUNKS]: 'key', [ENDS]: 'recordingId', [PARTIALS]: 'key' };
let dbPromise = null;

function openDb() {
  if (dbPromise) return dbPromise;
  dbPromise = new Promise((resolve) => {
    if (!('indexedDB' in window)) {
      resolve(null);
      return;
    }
    let req;
    try {
      req = indexedDB.open(DB_NAME, DB_VERSION);
    } catch {
      resolve(null);
      return;
    }
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(CHUNKS)) db.createObjectStore(CHUNKS, { keyPath: 'key' });
      if (!db.objectStoreNames.contains(ENDS)) db.createObjectStore(ENDS, { keyPath: 'recordingId' });
      if (!db.objectStoreNames.contains(PARTIALS)) db.createObjectStore(PARTIALS, { keyPath: 'key' });
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => resolve(null);
    req.onblocked = () => resolve(null);
  });
  return dbPromise;
}

function idbRequest(db, storeName, mode, fn) {
  return new Promise((resolve, reject) => {
    let tx;
    try {
      tx = db.transaction(storeName, mode);
    } catch (e) {
      reject(e);
      return;
    }
    const store = tx.objectStore(storeName);
    let result;
    const req = fn(store);
    if (req) req.onsuccess = () => { result = req.result; };
    tx.oncomplete = () => resolve(result);
    tx.onerror = () => reject(tx.error || new Error('IndexedDB 오류'));
    tx.onabort = () => reject(tx.error || new Error('IndexedDB 중단'));
  });
}

async function storePut(storeName, value) {
  const db = await openDb();
  if (db) {
    try {
      await idbRequest(db, storeName, 'readwrite', (s) => s.put(value));
      return;
    } catch (e) {
      console.warn('IndexedDB 저장 실패, 메모리에 보관합니다', e);
    }
  }
  memory[storeName].set(value[KEY_PATH[storeName]], value);
}

async function storeDelete(storeName, key) {
  memory[storeName].delete(key);
  const db = await openDb();
  if (!db) return;
  try {
    await idbRequest(db, storeName, 'readwrite', (s) => s.delete(key));
  } catch (e) {
    console.warn('IndexedDB 삭제 실패', e);
  }
}

async function storeGetAll(storeName) {
  const out = new Map();
  const db = await openDb();
  if (db) {
    try {
      const rows = await idbRequest(db, storeName, 'readonly', (s) => s.getAll());
      for (const row of rows || []) out.set(row[KEY_PATH[storeName]], row);
    } catch (e) {
      console.warn('IndexedDB 읽기 실패', e);
    }
  }
  for (const [k, v] of memory[storeName]) out.set(k, v);
  return Array.from(out.values());
}

// ---------- 업로드 큐 ----------

const queue = {
  pending: 0,
  processing: false,
  rerun: false,
  failures: 0,
  retryTimer: null,
  nextRetryAt: 0,
  lastError: '',
};

// 항목별 재시도 상태: key -> { failures, notBefore }
const itemRetry = new Map();

function extFor(mimeType) {
  const m = (mimeType || '').toLowerCase();
  if (m.includes('mp4') || m.includes('m4a') || m.includes('aac')) return 'm4a';
  if (m.includes('ogg')) return 'ogg';
  return 'webm';
}

function isPermanentError(e) {
  if (!(e instanceof ApiError)) return false;
  const s = e.status;
  return s >= 400 && s < 500 && s !== 401 && s !== 403 && s !== 408 && s !== 429;
}

async function enqueueChunk(record) {
  await storePut(CHUNKS, record);
  kickQueue();
}

async function enqueueEnd(recordingId, lastSeq) {
  await storePut(ENDS, { recordingId, lastSeq });
  kickQueue();
}

// 탭이 닫히며 남은 '녹음 중이던 조각'을 일반 업로드 조각으로 바꾼다.
// force=true면 오래되지 않았어도 바꾼다 (그 녹음을 이 탭에서 이어서 녹음하려는 경우).
async function recoverPartials({ recordingId = null, force = false } = {}) {
  let moved = 0;
  try {
    const partials = await storeGetAll(PARTIALS);
    const chunkKeys = new Set((await storeGetAll(CHUNKS)).map((c) => c.key));
    const now = Date.now();
    for (const p of partials) {
      if (session && session.recordingId === p.recordingId) continue;
      if (recordingId != null && p.recordingId !== recordingId) continue;
      if (!force && now - (p.updatedAt || 0) < PARTIAL_STALE_MS) continue;
      if (!chunkKeys.has(p.key) && p.blob && p.blob.size > 0) {
        await storePut(CHUNKS, {
          key: p.key,
          recordingId: p.recordingId,
          seq: p.seq,
          offsetMs: p.offsetMs,
          leadMs: overlapValue(p.leadMs),
          tailMs: 0,
          blob: p.blob,
          mimeType: p.mimeType,
        });
        moved += 1;
      }
      await storeDelete(PARTIALS, p.key);
    }
  } catch (e) {
    console.warn('남은 녹음 조각 복구 실패', e);
  }
  if (moved) {
    toast(`닫히기 전까지 녹음된 조각 ${moved}개를 찾아서 올립니다`, 'info', 6000);
    kickQueue();
  }
  return moved;
}

export function kickQueue() {
  if (queue.retryTimer) {
    clearTimeout(queue.retryTimer);
    queue.retryTimer = null;
  }
  queue.nextRetryAt = 0;
  processQueue();
}

async function processQueue() {
  if (queue.processing) {
    queue.rerun = true;
    return;
  }
  queue.processing = true;
  queue.rerun = false;
  try {
    for (;;) {
      const chunks = await storeGetAll(CHUNKS);
      const ends = await storeGetAll(ENDS);
      chunks.sort((a, b) => (a.recordingId - b.recordingId) || (a.seq - b.seq));
      ends.sort((a, b) => a.recordingId - b.recordingId);
      queue.pending = chunks.length + ends.length;
      notify();

      if (!chunks.length && !ends.length) {
        itemRetry.clear();
        queue.failures = 0;
        queue.lastError = '';
        break;
      }

      // 항목별 백오프: 한 조각이 계속 실패해도 다른 조각·다른 녹음은 계속 올라가게 한다.
      const now = Date.now();
      const ready = (key) => {
        const r = itemRetry.get(key);
        return !r || r.notBefore <= now;
      };
      const recordingsWithChunks = new Set(chunks.map((c) => c.recordingId));
      let task = null;
      const readyChunk = chunks.find((c) => ready(`c:${c.key}`));
      if (readyChunk) {
        task = { type: 'chunk', item: readyChunk, retryKey: `c:${readyChunk.key}` };
      } else {
        // /end는 그 녹음의 조각이 전부 올라간 뒤에만 보낸다.
        const readyEnd = ends.find((e) => !recordingsWithChunks.has(e.recordingId) && ready(`e:${e.recordingId}`));
        if (readyEnd) task = { type: 'end', item: readyEnd, retryKey: `e:${readyEnd.recordingId}` };
      }
      if (!task) {
        let wakeAt = Infinity;
        for (const r of itemRetry.values()) {
          if (r.notBefore > now) wakeAt = Math.min(wakeAt, r.notBefore);
        }
        if (wakeAt === Infinity) wakeAt = now + BASE_BACKOFF_MS;
        const delay = Math.max(250, wakeAt - now);
        queue.nextRetryAt = now + delay;
        queue.retryTimer = setTimeout(() => {
          queue.retryTimer = null;
          queue.nextRetryAt = 0;
          processQueue();
        }, delay);
        notify();
        break;
      }

      try {
        if (task.type === 'chunk') {
          const c = task.item;
          const fd = new FormData();
          fd.append('file', c.blob, `chunk-${c.seq}.${extFor(c.mimeType)}`);
          fd.append('seq', String(c.seq));
          fd.append('offsetMs', String(c.offsetMs));
          // 예전 버전이 저장한 조각에는 leadMs/tailMs가 없다 → 0(겹침 없음)
          fd.append('leadMs', String(overlapValue(c.leadMs)));
          fd.append('tailMs', String(overlapValue(c.tailMs)));
          await api('POST', `/api/recordings/${c.recordingId}/chunks`, fd);
          await storeDelete(CHUNKS, c.key);
        } else {
          const e = task.item;
          await api('POST', `/api/recordings/${e.recordingId}/end`, { lastSeq: e.lastSeq });
          await storeDelete(ENDS, e.recordingId);
          window.dispatchEvent(new CustomEvent('studynote:recording-ended', { detail: { id: e.recordingId } }));
        }
        itemRetry.delete(task.retryKey);
        queue.failures = 0;
        queue.lastError = '';
      } catch (err) {
        if (isPermanentError(err)) {
          console.warn('업로드를 포기합니다', task, err);
          itemRetry.delete(task.retryKey);
          if (task.type === 'chunk') await storeDelete(CHUNKS, task.item.key);
          else await storeDelete(ENDS, task.item.recordingId);
          continue;
        }
        const prev = itemRetry.get(task.retryKey);
        const failures = Math.min((prev ? prev.failures : 0) + 1, 30);
        const base = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * 2 ** (failures - 1));
        const delay = Math.min(MAX_BACKOFF_MS, Math.round(base * (0.85 + Math.random() * 0.3)));
        itemRetry.set(task.retryKey, { failures, notBefore: Date.now() + delay });
        queue.failures = Math.min(queue.failures + 1, 30);
        queue.lastError = err && err.message ? err.message : '업로드 실패';
        notify();
        continue;
      }
    }
  } catch (e) {
    console.error('업로드 큐 처리 오류', e);
  } finally {
    queue.processing = false;
  }
  if (queue.rerun && !queue.retryTimer) {
    queue.rerun = false;
    processQueue();
  }
  notify();
}

// ---------- 녹음 세션 ----------

let session = null;
let startingState = false;

export function getRecorderState() {
  if (session) {
    return {
      status: session.status,
      recordingId: session.recordingId,
      pageId: session.pageId,
      title: session.title,
      startedAt: session.startedAt,
    };
  }
  return { status: startingState ? 'starting' : 'idle', recordingId: null, pageId: null, title: '', startedAt: 0 };
}

export function getActiveRecordingId() {
  return session ? session.recordingId : null;
}

function pickMimeType() {
  if (typeof MediaRecorder === 'undefined') return null;
  const candidates = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4'];
  for (const t of candidates) {
    try {
      if (MediaRecorder.isTypeSupported(t)) return t;
    } catch {
      // isTypeSupported 미지원 브라우저
    }
  }
  return '';
}

function baseMime(mimeType) {
  return (mimeType || '').split(';')[0].trim() || 'audio/webm';
}

function stopStreams(streams) {
  for (const s of streams) {
    for (const t of s.getTracks()) {
      try {
        t.stop();
      } catch {
        // 이미 끝난 트랙
      }
    }
  }
}

function mediaErrorMessage(e, mode) {
  const name = e && e.name;
  if (name === 'NotAllowedError' || name === 'SecurityError') {
    return mode === 'ZOOM' ? '화면 공유가 취소되었거나 권한이 거부되었습니다' : '마이크 권한이 거부되었습니다';
  }
  if (name === 'NotFoundError' || name === 'OverconstrainedError') return '사용할 수 있는 마이크가 없습니다';
  if (name === 'NotReadableError') return '다른 프로그램이 장치를 사용 중입니다';
  return e && e.message ? e.message : '녹음 장치를 열 수 없습니다';
}

async function acquireMic() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    throw new Error('이 브라우저는 마이크 녹음을 지원하지 않습니다 (HTTPS 접속이 필요합니다)');
  }
  return navigator.mediaDevices.getUserMedia(MIC_CONSTRAINTS);
}

export async function startRecording({ pageId = null, mode = 'MIC', language = '', title = '', resume = null } = {}) {
  if (session || startingState) throw new Error('이미 녹음 중입니다');
  if (resume) {
    if ((Number(resume.remainingMs) || 0) < 10000) throw new Error('최대 녹음 시간이 거의 다 되어 이어서 녹음할 수 없습니다');
    mode = resume.mode === 'ZOOM' ? 'ZOOM' : 'MIC';
  }
  if (typeof MediaRecorder === 'undefined') throw new Error('이 브라우저는 녹음을 지원하지 않습니다');

  startingState = true;
  notify();
  const streams = [];
  let audioCtx = null;
  let recordStream = null;
  let sourceTracks = [];

  try {
    if (mode === 'ZOOM') {
      if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
        throw new Error('이 브라우저는 화면 소리 녹음을 지원하지 않습니다 (PC용 Chrome·Edge 권장)');
      }
      let display;
      try {
        display = await navigator.mediaDevices.getDisplayMedia({
          video: true,
          audio: { suppressLocalAudioPlayback: false },
          systemAudio: 'include',
        });
      } catch (e) {
        throw new Error(mediaErrorMessage(e, 'ZOOM'));
      }
      streams.push(display);
      const sysTracks = display.getAudioTracks();
      if (!sysTracks.length) {
        throw new Error("화면 공유 창에서 '시스템 오디오 공유'를 체크하세요");
      }
      for (const t of display.getVideoTracks()) t.stop();

      let mic = null;
      try {
        mic = await acquireMic();
        streams.push(mic);
      } catch (e) {
        toast(`마이크를 쓸 수 없어 시스템 소리만 녹음합니다 (${mediaErrorMessage(e, 'MIC')})`, 'error', 7000);
      }

      const Ctx = window.AudioContext || window.webkitAudioContext;
      audioCtx = new Ctx();
      const dest = audioCtx.createMediaStreamDestination();
      audioCtx.createMediaStreamSource(new MediaStream(sysTracks)).connect(dest);
      if (mic) audioCtx.createMediaStreamSource(mic).connect(dest);
      if (audioCtx.state === 'suspended') {
        try {
          await audioCtx.resume();
        } catch {
          // 사용자 제스처 없이 재개 실패해도 녹음은 진행
        }
      }
      recordStream = dest.stream;
      sourceTracks = sysTracks;
    } else {
      let mic;
      try {
        mic = await acquireMic();
      } catch (e) {
        throw new Error(mediaErrorMessage(e, 'MIC'));
      }
      streams.push(mic);
      recordStream = mic;
      sourceTracks = mic.getAudioTracks();
    }

    let detail;
    let resumeElapsed = 0;
    let firstSeq = 0;
    if (resume) {
      // 끊긴 녹음 이어서: 새 녹음을 만들지 않고, 서버에 올라온 조각과 이 브라우저에 남은 조각 다음 번호부터 잇는다
      detail = { id: resume.id, pageId: resume.pageId ?? null, title: resume.title || '' };
      resumeElapsed = Math.max(0, Number(resume.elapsedMs) || 0);
      firstSeq = Math.max(0, Number(resume.nextSeq) || 0);
      await recoverPartials({ recordingId: resume.id, force: true });
      for (const c of await storeGetAll(CHUNKS)) {
        if (c.recordingId === resume.id && c.seq + 1 > firstSeq) firstSeq = c.seq + 1;
      }
      const limit = Number(resume.maxSeqExclusive) || 0;
      if (limit && firstSeq >= limit - 1) {
        throw new Error('이 녹음은 조각 수 한도에 닿아 이어서 녹음할 수 없습니다. 끝내고 새로 녹음하세요');
      }
    } else {
      detail = await api('POST', '/api/recordings', {
        pageId: pageId ?? null,
        mode,
        language: language || null,
        title: title && title.trim() ? title.trim() : null,
      });
    }

    const startedAt = Date.now() - resumeElapsed;
    const { chunkMs, overlapMs } = chunkTiming();
    let maxMs = MAX_MS;
    if (resume) {
      maxMs = Math.min(MAX_MS, resumeElapsed + Math.max(0, Number(resume.remainingMs) || 0));
    } else {
      const serverStart = parseLocalIso(detail.startedAt);
      const serverMax = parseLocalIso(detail.maxEndAt);
      if (Number.isFinite(serverStart) && Number.isFinite(serverMax) && serverMax > serverStart) {
        maxMs = Math.min(MAX_MS, serverMax - serverStart);
      }
    }

    const s = {
      status: 'recording',
      recordingId: detail.id,
      pageId: detail.pageId ?? null,
      title: detail.title || '',
      mode,
      startedAt,
      t0: performance.now(),
      maxMs,
      chunkMs,
      overlapMs,
      nextSeq: firstSeq,
      lastEnqueuedSeq: firstSeq - 1,
      mimeType: pickMimeType(),
      stream: recordStream,
      streams,
      audioCtx,
      current: null,
      next: null,
      pendingStops: new Set(),
      wakeLock: null,
      tickTimer: null,
      stepTimer: null,
    };
    session = s;
    startingState = false;

    const onSourceEnded = () => {
      if (session === s && s.status === 'recording') {
        stopRecording(mode === 'ZOOM' ? '화면 공유가 끝나서 녹음을 종료했습니다' : '마이크 연결이 끊겨 녹음을 종료했습니다');
      }
    };
    for (const t of sourceTracks) t.addEventListener('ended', onSourceEnded);

    try {
      // 이어서 녹음이면 경과 시간을 녹음 시작 시점부터 센다 (조각 시작 위치가 실제 수업 시각과 맞게)
      s.t0 = performance.now() - resumeElapsed;
      s.current = startChunk(s, resumeElapsed, resumeElapsed);
      scheduleStep(s);
    } catch (e) {
      session = null;
      stopStreams(streams);
      closeCtx(audioCtx);
      if (!resume) await enqueueEnd(detail.id, -1);
      throw new Error(`녹음을 시작할 수 없습니다: ${e.message || e}`);
    }

    s.tickTimer = setInterval(() => tick(s), 1000);
    requestWakeLock(s);
    if (!resume) savePrefs({ mode, language });
    // >>> live-caption
    startLiveCaption({ recordingId: detail.id, stream: recordStream });
    // <<< live-caption
    notify();
    window.dispatchEvent(new CustomEvent('studynote:recording-started', { detail: { id: detail.id, pageId: s.pageId } }));
    return detail;
  } catch (e) {
    startingState = false;
    if (!session || session.streams !== streams) {
      stopStreams(streams);
      closeCtx(audioCtx);
    }
    notify();
    throw e;
  }
}

function closeCtx(ctx) {
  if (ctx && ctx.state !== 'closed') {
    ctx.close().catch(() => {});
  }
}

// 녹음 시작 시점(t0) 기준 경과 시간(ms). performance.now 기준이라 시계 변경·setTimeout 누적 오차에 영향받지 않는다.
function elapsedMs(s) {
  return performance.now() - s.t0;
}

// 조각 녹음기 하나를 켠다. offsetMs는 명목상 시작 위치(k × 조각 길이), 실제 소리는 그보다 앞(겹침)에서 시작할 수 있다.
function startChunk(s, offsetMs, startRel) {
  const seq = s.nextSeq;
  const options = { audioBitsPerSecond: 32000 };
  if (s.mimeType) options.mimeType = s.mimeType;
  const rec = new MediaRecorder(s.stream, options);
  const mimeType = baseMime(rec.mimeType || s.mimeType);
  const parts = [];
  let resolveDone;
  const done = new Promise((resolve) => { resolveDone = resolve; });
  const chunk = { rec, seq, offsetMs, startRel, leadMs: 0, tailMs: 0, discard: false, done };
  const key = `${s.recordingId}:${seq}`;
  let saving = null;
  let stopped = false;

  // 지금까지 녹음된 소리를 통째로 저장 (앞 저장이 끝나지 않았으면 건너뛰고 다음 번에 저장)
  const savePartial = () => {
    if (saving || stopped || chunk.discard || !parts.length) return;
    saving = storePut(PARTIALS, {
      key,
      recordingId: s.recordingId,
      seq,
      offsetMs,
      leadMs: chunk.leadMs,
      mimeType,
      blob: new Blob(parts, { type: mimeType }),
      updatedAt: Date.now(),
    }).catch((e) => console.warn('녹음 중간 저장 실패', e)).finally(() => { saving = null; });
  };

  rec.ondataavailable = (e) => {
    if (e.data && e.data.size > 0) parts.push(e.data);
    if (rec.state === 'recording') savePartial();
  };
  rec.onstop = async () => {
    stopped = true;
    try {
      if (saving) await saving;
      if (chunk.discard) {
        await storeDelete(PARTIALS, key);
        return;
      }
      const blob = new Blob(parts, { type: mimeType });
      if (blob.size > 0) {
        await enqueueChunk({
          key,
          recordingId: s.recordingId,
          seq,
          offsetMs,
          leadMs: chunk.leadMs,
          tailMs: chunk.tailMs,
          blob,
          mimeType,
        });
        if (seq > s.lastEnqueuedSeq) s.lastEnqueuedSeq = seq;
      }
      await storeDelete(PARTIALS, key);
    } catch (err) {
      console.error('조각 저장 실패', err);
    } finally {
      s.pendingStops.delete(done);
      resolveDone();
    }
  };
  rec.onerror = (ev) => {
    console.error('MediaRecorder 오류', ev && ev.error);
    if (session === s && s.status === 'recording') stopRecording('녹음 장치 오류로 녹음을 종료했습니다');
  };

  rec.start(PARTIAL_SLICE_MS);
  s.nextSeq += 1;
  return chunk;
}

function stopChunk(s, chunk) {
  s.pendingStops.add(chunk.done);
  try {
    if (chunk.rec.state !== 'inactive') chunk.rec.stop();
  } catch (e) {
    console.error('조각 종료 실패', e);
  }
}

// 겹침 구간 안에서 녹음이 끝나면, 미리 켠 다음 조각은 소리가 전부 현재 조각 안에 들어 있으므로 버린다.
// 번호(seq)도 돌려놓아 서버가 기다리는 조각 수(lastSeq + 1)와 어긋나지 않게 한다.
function discardNext(s) {
  const nx = s.next;
  if (!nx) return;
  s.next = null;
  nx.discard = true;
  if (s.nextSeq === nx.seq + 1) s.nextSeq = nx.seq;
  try {
    if (nx.rec.state !== 'inactive') nx.rec.stop();
  } catch (e) {
    console.error('겹침 조각 종료 실패', e);
  }
}

// 현재 시각에 해야 할 일을 처리한다: (명목 끝 - 겹침)에 다음 녹음기 켜기, 명목 끝에 현재 녹음기 끄기.
// 타이머가 늦게 불려도(백그라운드 탭) 시각을 보고 밀린 일을 처리하므로 경계가 누적해서 밀리지 않는다.
function step(s) {
  if (session !== s || s.status !== 'recording') return;
  for (;;) {
    const cur = s.current;
    if (!cur) return;
    const now = elapsedMs(s);
    if (now >= s.maxMs) {
      stopRecording('최대 녹음 시간(9시간)에 도달해 자동 종료했습니다');
      return;
    }
    const end = cur.offsetMs + s.chunkMs;
    if (!s.next) {
      // 녹음이 최대 시간 전에 끝나는 마지막 조각이면 다음 조각을 미리 켜지 않는다.
      if (end >= s.maxMs || now < end - s.overlapMs) return;
      try {
        s.next = startChunk(s, end, now);
      } catch (e) {
        console.error('새 조각 시작 실패', e);
        stopRecording('녹음 조각을 이어서 만들 수 없어 녹음을 종료했습니다');
        return;
      }
      continue;
    }
    if (now < end) return;
    // 두 녹음기가 함께 돈 시간이 실제 겹침. 양쪽에 같은 값을 넣어 워커가 같은 지점에서 자르게 한다.
    const nx = s.next;
    const overlap = overlapValue(now - nx.startRel);
    cur.tailMs = overlap;
    nx.leadMs = overlap;
    stopChunk(s, cur);
    s.current = nx;
    s.next = null;
  }
}

function scheduleStep(s) {
  if (s.stepTimer) clearTimeout(s.stepTimer);
  s.stepTimer = null;
  if (session !== s || s.status !== 'recording' || !s.current) return;
  const end = s.current.offsetMs + s.chunkMs;
  let target = s.next ? end : end - s.overlapMs;
  if (!s.next && end >= s.maxMs) target = s.maxMs;
  target = Math.min(target, s.maxMs);
  const delay = Math.max(0, Math.ceil(target - elapsedMs(s)));
  s.stepTimer = setTimeout(() => {
    s.stepTimer = null;
    step(s);
    scheduleStep(s);
  }, delay);
}

function tick(s) {
  if (session !== s || s.status !== 'recording') return;
  if (elapsedMs(s) >= s.maxMs) {
    stopRecording('최대 녹음 시간(9시간)에 도달해 자동 종료했습니다');
    return;
  }
  // 조각 타이머가 밀렸을 때를 대비한 보조 점검
  step(s);
  if (session === s && s.status === 'recording' && !s.stepTimer) scheduleStep(s);
  updateBar();
}

export async function stopRecording(message) {
  const s = session;
  if (!s || s.status !== 'recording') return;
  s.status = 'stopping';
  clearInterval(s.tickTimer);
  if (s.stepTimer) clearTimeout(s.stepTimer);
  s.stepTimer = null;
  notify();

  // >>> live-caption
  stopLiveCaption();
  // <<< live-caption
  // 겹침 구간에서 미리 켠 다음 조각은 버리고, 현재 조각은 뒤 겹침 없이(tailMs = 0) 마지막 조각으로 끝낸다.
  discardNext(s);
  const cur = s.current;
  s.current = null;
  if (cur) {
    cur.tailMs = 0;
    stopChunk(s, cur);
  }

  let allStopped = false;
  const waitAll = Promise.all(Array.from(s.pendingStops)).then(() => { allStopped = true; });
  await Promise.race([waitAll, new Promise((r) => setTimeout(r, STOP_WAIT_MS))]);

  stopStreams(s.streams);
  closeCtx(s.audioCtx);
  releaseWakeLock(s);

  // 모든 조각 저장이 끝났으면 실제로 큐에 넣은 마지막 seq, 시간 초과면 마지막으로 만든 seq
  // (늦게 저장될 조각을 expected_chunks에서 빼면 서버가 먼저 요약을 시작해 그 조각이 409로 버려짐)
  const lastSeq = allStopped ? s.lastEnqueuedSeq : s.nextSeq - 1;
  await enqueueEnd(s.recordingId, lastSeq);

  const id = s.recordingId;
  session = null;
  notify();
  window.dispatchEvent(new CustomEvent('studynote:recording-stopped', { detail: { id, pageId: s.pageId } }));
  toast(message || '녹음을 종료했습니다. 업로드가 끝나면 받아쓰기가 시작됩니다.', message ? 'error' : 'info', 6000);
}

async function requestWakeLock(s) {
  try {
    if ('wakeLock' in navigator && document.visibilityState === 'visible') {
      const lock = await navigator.wakeLock.request('screen');
      if (session === s) s.wakeLock = lock;
      else lock.release().catch(() => {});
    }
  } catch {
    // 화면 꺼짐 방지는 선택 기능
  }
}

function releaseWakeLock(s) {
  if (s.wakeLock) {
    s.wakeLock.release().catch(() => {});
    s.wakeLock = null;
  }
}

// ---------- 설정 기억 ----------

function loadPrefs() {
  try {
    const raw = localStorage.getItem(PREF_KEY);
    const p = raw ? JSON.parse(raw) : {};
    return { mode: p.mode === 'ZOOM' ? 'ZOOM' : 'MIC', language: typeof p.language === 'string' ? p.language : '' };
  } catch {
    return { mode: 'MIC', language: '' };
  }
}

function savePrefs(p) {
  try {
    localStorage.setItem(PREF_KEY, JSON.stringify(p));
  } catch {
    // 기억하지 못해도 동작에는 문제 없음
  }
}

// ---------- 시작 대화상자 ----------

export async function openRecorderDialog({ pageId = null, pageTitle = '', skipInterrupted = false } = {}) {
  if (session || startingState) {
    toast('이미 녹음 중입니다. 사이드바 아래에서 확인하세요.', 'error');
    return;
  }
  if (!skipInterrupted) {
    // 끊긴 녹음이 남아 있으면 먼저 이어서/끝내기를 고르게 한다 ('나중에'를 누르면 새 녹음 창으로)
    const list = await fetchInterrupted();
    if (list.length && !session && !startingState) {
      let decided = false;
      openInterruptedDialog(list[0], {
        onDone: () => {
          if (!decided && !session && !startingState) {
            decided = true;
            openRecorderDialog({ pageId, pageTitle, skipInterrupted: true });
          }
        },
      });
      return;
    }
  }
  const prefs = loadPrefs();
  const zoomSupported = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);

  const modeMic = h('input', { type: 'radio', name: 'rec-mode', value: 'MIC', checked: prefs.mode !== 'ZOOM' || !zoomSupported });
  const modeZoom = h('input', { type: 'radio', name: 'rec-mode', value: 'ZOOM', checked: prefs.mode === 'ZOOM' && zoomSupported, disabled: !zoomSupported });
  const langSelect = h('select', { class: 'input' },
    Object.entries(LANGUAGE_LABEL).map(([v, label]) => h('option', { value: v, text: label, selected: v === prefs.language })));
  const titleInput = h('input', { type: 'text', class: 'input', maxlength: '200', placeholder: '비우면 "날짜 시각 수업 녹음"' });
  const errorBox = h('div', { class: 'alert alert-error', hidden: true, role: 'alert' });
  const zoomHint = h('p', { class: 'hint', text: "공유 창에서 Zoom 창(또는 전체 화면)을 고르고 '시스템 오디오 공유'를 켜세요. 내 마이크 소리도 함께 섞어 녹음합니다." });

  const body = [
    pageTitle ? h('p', { class: 'modal-context' }, icon('page'), h('span', { text: pageTitle })) : null,
    h('fieldset', { class: 'field radio-group' },
      h('legend', { text: '녹음 방식' }),
      h('label', { class: 'choice' }, modeMic,
        h('span', { class: 'choice-text' }, h('span', { class: 'choice-title', text: '마이크' }), h('span', { class: 'choice-desc', text: '강의실 수업' }))),
      h('label', { class: 'choice' }, modeZoom,
        h('span', { class: 'choice-text' },
          h('span', { class: 'choice-title', text: '화면 소리 + 마이크' }),
          h('span', { class: 'choice-desc', text: zoomSupported ? 'Zoom 수업' : '이 브라우저는 지원하지 않습니다' })))),
    zoomHint,
    h('div', { class: 'field' }, h('label', { text: '수업 언어' }), langSelect),
    h('div', { class: 'field' }, h('label', { text: '제목 (선택)' }), titleInput),
    h('p', { class: 'hint', text: '최대 9시간까지 녹음됩니다. 녹음 중에는 이 탭을 닫지 마세요. 다른 페이지로 이동해도 녹음은 계속됩니다.' }),
    errorBox,
  ];

  const syncHint = () => { zoomHint.hidden = !modeZoom.checked; };
  modeMic.addEventListener('change', syncHint);
  modeZoom.addEventListener('change', syncHint);
  syncHint();

  openDialog({
    title: '녹음 시작',
    body,
    actions: [
      { label: '취소' },
      {
        label: '녹음 시작',
        primary: true,
        onClick: async ({ button }) => {
          errorBox.hidden = true;
          button.textContent = '준비 중…';
          try {
            await startRecording({
              pageId,
              mode: modeZoom.checked ? 'ZOOM' : 'MIC',
              language: langSelect.value,
              title: titleInput.value,
            });
            toast('녹음을 시작했습니다');
            return true;
          } catch (e) {
            errorBox.textContent = e.message || String(e);
            errorBox.hidden = false;
            button.textContent = '녹음 시작';
            return false;
          }
        },
      },
    ],
  });
  setTimeout(() => titleInput.focus(), 0);
}

// ---------- 미니 표시줄 ----------

const bar = {
  root: null,
  idle: null,
  idleLabel: null,
  active: null,
  dot: null,
  state: null,
  elapsed: null,
  titleLink: null,
  pending: null,
  stopBtn: null,
  queueLine: null,
  queueText: null,
  queueRetry: null,
  retryBtn: null,
};

function notify() {
  updateBar();
  window.dispatchEvent(new CustomEvent('studynote:recorder', { detail: getRecorderState() }));
}

function buildBar(root) {
  bar.root = root;
  bar.idleLabel = h('span', { text: '녹음 시작' });
  bar.idle = h('button', { type: 'button', class: 'sb-row rec-idle', onclick: () => openRecorderDialog({}) },
    icon('mic'), bar.idleLabel);

  bar.dot = h('span', { class: 'rec-dot live', 'aria-hidden': 'true' });
  bar.state = h('span', { class: 'rec-state', text: '녹음 중' });
  bar.elapsed = h('span', { class: 'rec-elapsed', text: '00:00:00' });
  bar.stopBtn = h('button', {
    type: 'button',
    class: 'rec-stop',
    title: '녹음 종료',
    'aria-label': '녹음 종료',
    onclick: () => {
      if (window.confirm('녹음을 종료할까요?')) stopRecording();
    },
  }, icon('stop', 12), h('span', { text: '종료' }));
  bar.titleLink = h('a', { class: 'rec-title', href: '#/recordings' });
  bar.pending = h('span', { class: 'rec-pending', hidden: true });
  bar.active = h('div', { class: 'rec-live', role: 'status' },
    h('div', { class: 'rec-live-top' }, bar.dot, bar.state, bar.elapsed, bar.stopBtn),
    h('div', { class: 'rec-live-sub' }, bar.titleLink, bar.pending));

  bar.queueText = h('span', {});
  bar.queueRetry = h('span', { class: 'rec-queue-retry' });
  bar.retryBtn = h('button', { type: 'button', class: 'link-btn', text: '지금 다시 시도', onclick: () => kickQueue() });
  bar.queueLine = h('div', { class: 'rec-queue' }, bar.queueText, bar.queueRetry, bar.retryBtn);
  root.replaceChildren(bar.active, bar.idle, bar.queueLine);
}

function updateBar() {
  if (!bar.root) return;
  const s = session;
  bar.root.classList.toggle('is-live', !!s);
  if (s) {
    bar.active.hidden = false;
    bar.idle.hidden = true;
    const elapsed = Date.now() - s.startedAt;
    bar.elapsed.textContent = formatDuration(elapsed);
    bar.elapsed.title = `남은 시간 ${formatDuration(s.maxMs - elapsed)}`;
    bar.state.textContent = s.status === 'stopping' ? '마무리 중' : '녹음 중';
    bar.dot.classList.toggle('live', s.status === 'recording');
    bar.titleLink.textContent = s.title || '녹음';
    bar.titleLink.setAttribute('href', `#/recordings/${s.recordingId}`);
    bar.stopBtn.disabled = s.status !== 'recording';
    bar.pending.hidden = queue.pending === 0;
    bar.pending.textContent = `업로드 대기 ${queue.pending}`;
  } else {
    bar.active.hidden = true;
    bar.idle.hidden = false;
    bar.idle.disabled = startingState;
    bar.idleLabel.textContent = startingState ? '준비 중…' : '녹음 시작';
  }
  if (queue.pending > 0 && (!s || queue.nextRetryAt)) {
    bar.queueLine.hidden = false;
    bar.queueText.textContent = s ? '업로드 재시도 대기' : `업로드 대기 ${queue.pending}개`;
    if (queue.nextRetryAt) {
      const sec = Math.max(0, Math.ceil((queue.nextRetryAt - Date.now()) / 1000));
      bar.queueRetry.textContent = `${sec}초 후 재시도`;
      bar.queueRetry.hidden = false;
      bar.queueLine.title = queue.lastError || '';
    } else {
      bar.queueRetry.textContent = queue.processing ? '올리는 중' : '';
      bar.queueRetry.hidden = !queue.processing;
      bar.queueLine.title = '';
    }
    bar.retryBtn.hidden = !queue.nextRetryAt;
    bar.queueLine.classList.toggle('error', !!queue.nextRetryAt);
  } else {
    bar.queueLine.hidden = true;
  }
}

export function initRecorder(barEl) {
  if (barEl) buildBar(barEl);
  updateBar();
  setInterval(() => {
    if (!session && queue.pending > 0) updateBar();
  }, 1000);

  window.addEventListener('beforeunload', (e) => {
    if (session || startingState || queue.pending > 0) {
      e.preventDefault();
      e.returnValue = '';
    }
  });
  window.addEventListener('online', () => kickQueue());
  document.addEventListener('visibilitychange', () => {
    const s = session;
    if (s && s.status === 'recording' && document.visibilityState === 'visible' && (!s.wakeLock || s.wakeLock.released)) {
      requestWakeLock(s);
    }
  });

  // 새로고침 전에 못 올린 조각·종료 요청 다시 보내기 (닫히며 남은 녹음 중 조각도 먼저 살린다)
  recoverPartials().finally(() => processQueue());

  // 녹음하던 탭이 새로고침·종료·컴퓨터 꺼짐으로 사라졌으면, 다시 들어왔을 때 이어서 녹음하거나 끝내게 묻는다
  if (canRecord()) setTimeout(() => { checkInterruptedRecordings(); }, 1500);
}

// ---------- 끊긴 녹음 ----------

let interruptedDialogOpen = false;

export async function fetchInterrupted() {
  await recoverPartials();
  let list;
  try {
    list = await api('GET', '/api/recordings/active');
  } catch {
    return [];
  }
  if (!Array.isArray(list)) return [];
  const endingIds = new Set((await storeGetAll(ENDS)).map((e) => e.recordingId));
  const localId = session ? session.recordingId : null;
  return list.filter((r) => r && r.id !== localId && !endingIds.has(r.id));
}

export async function checkInterruptedRecordings() {
  if (session || startingState || interruptedDialogOpen) return;
  const list = await fetchInterrupted();
  if (!list.length || session || startingState) return;
  openInterruptedDialog(list[0]);
}

function minutesText(ms) {
  if (ms == null) return '';
  const m = Math.floor(ms / 60000);
  return m < 1 ? '방금' : `${m}분 전`;
}

export function resumeRecording(info) {
  return startRecording({ resume: info });
}

export async function endInterrupted(id) {
  const res = await api('POST', `/api/recordings/${id}/end`, {});
  window.dispatchEvent(new CustomEvent('studynote:recording-ended', { detail: { id } }));
  return res;
}

export function openInterruptedDialog(info, { onDone } = {}) {
  if (interruptedDialogOpen) return;
  interruptedDialogOpen = true;
  // 마지막 조각이 한 조각 길이 + 2분 안에 올라왔으면 다른 기기에서 아직 녹음 중일 수 있다
  const maybeLive = info.sinceLastChunkMs != null && info.sinceLastChunkMs < chunkTiming().chunkMs + 120000;
  const errorBox = h('div', { class: 'alert alert-error', hidden: true, role: 'alert' });
  const body = [
    h('p', { text: '녹음하던 화면이 닫혀서 녹음이 멈춘 상태입니다. 같은 녹음에 이어서 녹음하거나, 지금까지 올라온 부분으로 끝내고 요약을 만들 수 있습니다.' }),
    h('dl', { class: 'props' },
      h('dt', { text: '제목' }), h('dd', { text: info.title || '녹음' }),
      h('dt', { text: '시작' }), h('dd', { text: formatDateTime(info.startedAt) }),
      h('dt', { text: '올라온 조각' }), h('dd', {
        text: `${info.chunkCount}개 (약 ${formatDuration(info.chunkCount * chunkTiming().chunkMs)})`
          + (info.sinceLastChunkMs != null ? `, 마지막 ${minutesText(info.sinceLastChunkMs)}` : ''),
      })),
    maybeLive ? h('div', { class: 'alert alert-info', text: '조각이 최근에 올라왔습니다. 다른 기기나 다른 탭에서 아직 녹음 중이라면 이 창은 닫고 그쪽을 쓰세요.' }) : null,
    h('p', { class: 'hint', text: '닫혀 있던 동안의 소리는 녹음되지 않았습니다. 이어서 녹음하면 받아쓰기에 그만큼 시간이 비어 있게 됩니다.' }),
    errorBox,
  ];
  openDialog({
    title: '끊긴 녹음이 있습니다',
    body,
    onClose: () => { interruptedDialogOpen = false; if (onDone) onDone(); },
    actions: [
      { label: '나중에' },
      {
        label: '끝내고 요약 만들기',
        onClick: async ({ button }) => {
          errorBox.hidden = true;
          const label = button.textContent;
          button.textContent = '끝내는 중…';
          try {
            await endInterrupted(info.id);
            toast('녹음을 끝냈습니다. 받아쓰기가 끝나면 요약이 시작됩니다.');
            return true;
          } catch (e) {
            errorBox.textContent = e.message || String(e);
            errorBox.hidden = false;
            button.textContent = label;
            return false;
          }
        },
      },
      {
        label: '이어서 녹음',
        primary: true,
        onClick: async ({ button }) => {
          errorBox.hidden = true;
          const label = button.textContent;
          button.textContent = '준비 중…';
          try {
            await resumeRecording(info);
            toast('같은 녹음에 이어서 녹음합니다');
            return true;
          } catch (e) {
            errorBox.textContent = e.message || String(e);
            errorBox.hidden = false;
            button.textContent = label;
            return false;
          }
        },
      },
    ],
  });
}
