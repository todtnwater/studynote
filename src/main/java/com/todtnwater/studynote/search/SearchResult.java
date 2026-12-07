package com.todtnwater.studynote.search;

// shared: 팀원으로 공유받은 페이지(또는 그 페이지에 붙은 녹음)라서 내 것이 아님
public record SearchResult(String kind, Long id, Long pageId, String title, String snippet, boolean shared) {
}
