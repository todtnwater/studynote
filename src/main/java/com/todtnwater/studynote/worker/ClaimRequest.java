package com.todtnwater.studynote.worker;

public record ClaimRequest(String workerId, WorkerInfo info) {
}
