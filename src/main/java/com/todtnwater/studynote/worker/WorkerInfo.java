package com.todtnwater.studynote.worker;

/** 워커가 claim·heartbeat 때 같이 보내는 상태. 예전 워커는 안 보내므로 전부 null일 수 있다. */
public record WorkerInfo(
        String whisperModel,
        String ollamaModel,
        Integer gpuTempC,
        Integer gpuMemUsedMb,
        Integer gpuMemTotalMb,
        Integer gpuUtil) {
}
