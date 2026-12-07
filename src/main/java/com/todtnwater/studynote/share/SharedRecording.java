package com.todtnwater.studynote.share;

import java.time.LocalDateTime;

// 공유 화면에 보이는 녹음 (요약만, 받아쓰기 없음). JPQL 생성자 식에서 바로 만든다.
public record SharedRecording(Long id, String title, LocalDateTime startedAt, String summary) {
}
