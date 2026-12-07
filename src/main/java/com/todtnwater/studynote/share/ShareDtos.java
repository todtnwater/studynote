package com.todtnwater.studynote.share;

import java.time.LocalDateTime;
import java.util.List;

public final class ShareDtos {

    private ShareDtos() {
    }

    public record ShareStatus(boolean enabled, String url, boolean includeChildren) {
    }

    public record ShareRequest(Boolean includeChildren) {
    }

    public record SharedTreeItem(Long id, Long parentId, String title, int sortOrder) {
    }

    public record SharedRef(Long id, String title) {
    }

    public record SharedSite(
            String title,
            String ownerName,
            boolean includeChildren,
            Long rootPageId,
            List<SharedTreeItem> pages) {
    }

    public record SharedPage(
            Long id,
            String title,
            String content,
            LocalDateTime updatedAt,
            List<SharedRef> breadcrumbs,
            List<SharedRef> children,
            List<SharedRecording> recordings) {
    }
}
