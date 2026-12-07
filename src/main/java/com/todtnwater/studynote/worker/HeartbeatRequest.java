package com.todtnwater.studynote.worker;

public record HeartbeatRequest(String workerId, WorkerInfo info) {
}
