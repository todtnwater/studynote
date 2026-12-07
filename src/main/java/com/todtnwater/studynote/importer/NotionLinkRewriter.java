package com.todtnwater.studynote.importer;

import java.util.Set;

/**
 * Notion 마크다운의 페이지 링크·이미지·첨부 링크를 StudyNote 주소로 바꾸는 순수 로직 (Spring 의존 없음).
 * 실제 페이지 id 조회와 파일 저장은 {@link Callbacks}로 위임.
 */
public final class NotionLinkRewriter {

    public static final long MAX_FILE_BYTES = 50L * 1024 * 1024;

    public static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "webp");

    public record StoredFile(long id, boolean image) {
    }

    public interface Callbacks {

        /** zip 안 .md/.csv 경로 → 새 페이지 id. 없으면 null. */
        Long pageIdForPath(String path);

        /** Notion 32 hex id → 새 페이지 id. 없으면 null. */
        Long pageIdForHexId(String hexId);

        /** zip 안에 있는 실제 경로(대소문자 등 보정). 없으면 null. */
        String existingFile(String path);

        /** 선언된 압축 해제 크기. 모르면 -1. */
        long fileSize(String path);

        /** 파일 저장. 실패하면 null (사유 경고는 구현이 남김). image는 실제 내용 기준 이미지 여부. */
        StoredFile storeFile(String path);

        /** zip 안에서 찾지 못한 링크 대상 (링크는 그대로/글자만 남김). 구현이 페이지당 한 번만 경고. */
        void unresolved(String target);

        void warn(String message);
    }

    private NotionLinkRewriter() {
    }

    public static String rewrite(String content, String baseDir, Callbacks cb) {
        return NotionMarkdown.rewriteLinks(content, link -> handle(link, baseDir, cb));
    }

    private static String handle(NotionMarkdown.MdLink link, String baseDir, Callbacks cb) {
        String dest = link.destination() == null ? "" : link.destination().strip();
        if (dest.isEmpty()) {
            return null;
        }
        if (NotionMarkdown.isExternal(dest)) {
            if (NotionMarkdown.isNotionUrl(dest)) {
                String hex = NotionMarkdown.findHexId(dest);
                Long pid = hex == null ? null : cb.pageIdForHexId(hex);
                if (pid != null) {
                    return link.withDestination("#/pages/" + pid, false);
                }
            }
            return null;
        }
        String path = NotionMarkdown.resolveLink(baseDir, dest);
        if (path == null) {
            return null;
        }
        String ext = NotionMarkdown.extension(path);
        String name = NotionMarkdown.fileName(path);
        if (ext.equals("md") || ext.equals("csv")) {
            Long pid = cb.pageIdForPath(path);
            if (pid == null) {
                String hex = NotionMarkdown.findHexId(name);
                if (hex != null) {
                    pid = cb.pageIdForHexId(hex);
                }
            }
            if (pid != null) {
                return link.withDestination("#/pages/" + pid, false);
            }
            cb.unresolved(name);
            return displayText(link, name);
        }

        String existing = cb.existingFile(path);
        if (existing == null && !baseDir.isEmpty()) {
            String fromRoot = NotionMarkdown.resolveLink("", dest);
            if (fromRoot != null) {
                existing = cb.existingFile(fromRoot);
            }
        }
        if (existing == null) {
            // [비대칭도](skewness) 같은 Notion 잔재 링크 → 손대지 않음
            cb.unresolved(path);
            return null;
        }
        String existingName = NotionMarkdown.fileName(existing);
        long size = cb.fileSize(existing);
        if (size > MAX_FILE_BYTES) {
            cb.warn("50MB를 넘어 가져오지 않은 파일: " + existingName);
            return displayText(link, existingName) + " *(50MB 초과로 가져오지 않은 파일: " + escapeInline(existingName) + ")*";
        }
        StoredFile stored = cb.storeFile(existing);
        if (stored == null) {
            return displayText(link, existingName) + " *(가져오지 못한 파일: " + escapeInline(existingName) + ")*";
        }
        // 이미지 여부는 대체 글자(alt)가 아니라 실제 대상 파일 기준
        return link.withDestination("/files/" + stored.id(), stored.image());
    }

    private static String displayText(NotionMarkdown.MdLink link, String fallback) {
        String text = link.text() == null ? "" : link.text().strip();
        return text.isEmpty() ? escapeInline(fallback) : text;
    }

    private static String escapeInline(String s) {
        return s.replace("\\", "\\\\").replace("*", "\\*").replace("_", "\\_")
                .replace("[", "\\[").replace("]", "\\]").replace("`", "\\`");
    }
}
