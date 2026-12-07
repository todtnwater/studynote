package com.todtnwater.studynote.page;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class PageDtos {

    private PageDtos() {
    }

    public record PageTreeItem(Long id, Long parentId, String title, int sortOrder) {
    }

    public record PageRef(Long id, String title) {
    }

    public record PageDetail(
            Long id,
            Long parentId,
            String title,
            String content,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            List<PageRef> breadcrumbs,
            List<PageRef> children,
            String access,
            int version,
            String ownerName) {
    }

    public record CreatePageRequest(
            Long parentId,
            @Size(max = 200, message = "제목은 200자 이하여야 합니다") String title) {
    }

    public record UpdatePageRequest(
            @NotNull(message = "제목을 입력하세요")
            @Size(min = 1, max = 200, message = "제목은 1~200자여야 합니다") String title,
            @Size(max = 2_000_000, message = "본문은 2,000,000자 이하여야 합니다") String content,
            Integer version) {
    }

    public record MovePageRequest(Long parentId, int sortOrder) {
    }
}
