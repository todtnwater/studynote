package com.todtnwater.studynote.recording;

public record CreateRecordingRequest(Long pageId, String mode, String language, String title) {
}
