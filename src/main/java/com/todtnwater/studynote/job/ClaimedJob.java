package com.todtnwater.studynote.job;

import java.util.Map;

public record ClaimedJob(Long jobId, String type, Long refId, int attempt, Map<String, Object> payload) {
}
