package com.todtnwater.studynote.worker;

import java.util.Map;

public record ClaimResponse(Long jobId, String type, Long refId, int attempt, Map<String, Object> payload) {
}
