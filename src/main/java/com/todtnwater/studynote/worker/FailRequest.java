package com.todtnwater.studynote.worker;

public record FailRequest(String workerId, String error, boolean retryable) {
}
