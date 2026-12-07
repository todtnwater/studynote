package com.todtnwater.studynote.search;

import java.io.IOException;
import java.io.Reader;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.page.PageAccess;

@Service
public class SearchService {

    public static final int MAX_RESULTS = 50;

    private static final Pattern BOOLEAN_OPERATORS = Pattern.compile("[+\\-<>()~*\"@]");
    private static final Pattern MARKDOWN_IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    // 내 페이지 + 팀원으로 공유받은 페이지. 공유받은 페이지가 없으면 IN () 없는 쪽을 쓴다 (빈 IN은 SQL 오류)
    private static final String PAGE_SELECT =
            "SELECT p.id, p.title, p.content, p.user_id, "
                    + "MATCH(p.title, p.content) AGAINST (:q IN BOOLEAN MODE) AS score "
                    + "FROM page p ";
    private static final String PAGE_ORDER =
            "AND MATCH(p.title, p.content) AGAINST (:q IN BOOLEAN MODE) "
                    + "ORDER BY score DESC, p.id DESC "
                    + "LIMIT 50";
    private static final String PAGE_SQL = PAGE_SELECT + "WHERE p.user_id = :userId " + PAGE_ORDER;
    private static final String PAGE_SQL_SHARED = PAGE_SELECT
            + "WHERE (p.user_id = :userId OR p.id IN (:sharedIds)) " + PAGE_ORDER;

    // 내 녹음 + 공유받은 페이지에 붙은 녹음
    private static final String RECORDING_SELECT =
            "SELECT r.id, r.page_id, r.title, r.summary, r.transcript, r.user_id, "
                    + "MATCH(r.title, r.transcript, r.summary) AGAINST (:q IN BOOLEAN MODE) AS score "
                    + "FROM recording r ";
    private static final String RECORDING_ORDER =
            "AND MATCH(r.title, r.transcript, r.summary) AGAINST (:q IN BOOLEAN MODE) "
                    + "ORDER BY score DESC, r.id DESC "
                    + "LIMIT 50";
    private static final String RECORDING_SQL = RECORDING_SELECT + "WHERE r.user_id = :userId " + RECORDING_ORDER;
    private static final String RECORDING_SQL_SHARED = RECORDING_SELECT
            + "WHERE (r.user_id = :userId OR r.page_id IN (:sharedIds)) " + RECORDING_ORDER;

    private final PageAccess pageAccess;

    @PersistenceContext
    private EntityManager entityManager;

    public SearchService(PageAccess pageAccess) {
        this.pageAccess = pageAccess;
    }

    @Transactional(readOnly = true)
    public List<SearchResult> search(Long userId, String rawQuery) {
        List<String> tokens = tokenize(rawQuery);
        if (tokens.isEmpty()) {
            return List.of();
        }
        String booleanQuery = buildBooleanQuery(tokens);
        String phrase = String.join(" ", tokens);
        List<Long> sharedIds = new ArrayList<>(pageAccess.sharedPageIds(userId));

        List<SearchResult> results = new ArrayList<>();

        Query pageQuery = entityManager.createNativeQuery(sharedIds.isEmpty() ? PAGE_SQL : PAGE_SQL_SHARED)
                .setParameter("q", booleanQuery)
                .setParameter("userId", userId);
        if (!sharedIds.isEmpty()) {
            pageQuery.setParameter("sharedIds", sharedIds);
        }
        @SuppressWarnings("unchecked")
        List<Object[]> pageRows = pageQuery.getResultList();
        for (Object[] row : pageRows) {
            if (results.size() >= MAX_RESULTS) {
                break;
            }
            Long id = toLong(row[0]);
            String title = toText(row[1]);
            String content = toText(row[2]);
            boolean shared = !userId.equals(toLong(row[3]));
            results.add(new SearchResult("PAGE", id, id, title, snippet(phrase, tokens, content, title), shared));
        }

        if (results.size() < MAX_RESULTS) {
            Query recordingQuery = entityManager
                    .createNativeQuery(sharedIds.isEmpty() ? RECORDING_SQL : RECORDING_SQL_SHARED)
                    .setParameter("q", booleanQuery)
                    .setParameter("userId", userId);
            if (!sharedIds.isEmpty()) {
                recordingQuery.setParameter("sharedIds", sharedIds);
            }
            @SuppressWarnings("unchecked")
            List<Object[]> recordingRows = recordingQuery.getResultList();
            for (Object[] row : recordingRows) {
                if (results.size() >= MAX_RESULTS) {
                    break;
                }
                Long id = toLong(row[0]);
                Long pageId = toLong(row[1]);
                String title = toText(row[2]);
                String summary = toText(row[3]);
                String transcript = toText(row[4]);
                boolean shared = !userId.equals(toLong(row[5]));
                results.add(new SearchResult("RECORDING", id, pageId, title,
                        snippet(phrase, tokens, summary, transcript, title), shared));
            }
        }
        return results;
    }

    List<String> tokenize(String rawQuery) {
        List<String> tokens = new ArrayList<>();
        if (rawQuery == null) {
            return tokens;
        }
        String cleaned = BOOLEAN_OPERATORS.matcher(rawQuery).replaceAll(" ").trim();
        if (cleaned.isEmpty()) {
            return tokens;
        }
        for (String part : WHITESPACE.split(cleaned)) {
            if (part.length() >= 2 && !tokens.contains(part)) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    String buildBooleanQuery(List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('+').append(token);
        }
        return sb.toString();
    }

    String snippet(String phrase, List<String> tokens, String... candidates) {
        String fallback = null;
        for (String candidate : candidates) {
            String text = clean(candidate);
            if (text.isEmpty()) {
                continue;
            }
            if (fallback == null) {
                fallback = text;
            }
            String lower = text.toLowerCase(Locale.ROOT);
            int index = -1;
            int matchLength = 0;
            int phraseIndex = lower.indexOf(phrase.toLowerCase(Locale.ROOT));
            if (phraseIndex >= 0) {
                index = phraseIndex;
                matchLength = phrase.length();
            } else {
                for (String token : tokens) {
                    int i = lower.indexOf(token.toLowerCase(Locale.ROOT));
                    if (i >= 0 && (index < 0 || i < index)) {
                        index = i;
                        matchLength = token.length();
                    }
                }
            }
            if (index >= 0) {
                int start = Math.max(0, index - 60);
                int end = Math.min(text.length(), index + matchLength + 60);
                StringBuilder sb = new StringBuilder();
                if (start > 0) {
                    sb.append('…');
                }
                sb.append(text, start, end);
                if (end < text.length()) {
                    sb.append('…');
                }
                return sb.toString();
            }
        }
        if (fallback == null) {
            return "";
        }
        if (fallback.length() <= 120) {
            return fallback;
        }
        return fallback.substring(0, 120) + "…";
    }

    private String clean(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String withoutImages = MARKDOWN_IMAGE.matcher(text).replaceAll(" ");
        return WHITESPACE.matcher(withoutImages).replaceAll(" ").trim();
    }

    private Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.valueOf(value.toString());
    }

    private String toText(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Clob clob) {
            try (Reader reader = clob.getCharacterStream()) {
                StringBuilder sb = new StringBuilder();
                char[] buffer = new char[8192];
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    sb.append(buffer, 0, read);
                }
                return sb.toString();
            } catch (SQLException | IOException e) {
                return "";
            }
        }
        if (value instanceof char[] chars) {
            return new String(chars);
        }
        return value.toString();
    }
}
