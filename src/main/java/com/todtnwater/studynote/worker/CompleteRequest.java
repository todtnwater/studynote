package com.todtnwater.studynote.worker;

public record CompleteRequest(String workerId, String text, String detectedLanguage, String summary) {
}
