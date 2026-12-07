package com.todtnwater.studynote.importer;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Notion 내보내기 마크다운/CSV/경로를 다루는 순수 도우미 (Spring 의존 없음 — 단독 테스트 가능).
 */
public final class NotionMarkdown {

    public static final int MAX_TITLE_LENGTH = 200;

    private static final Pattern NAME_WITH_ID = Pattern.compile("^(.*?)(?:^|\\s+)([0-9a-fA-F]{32})$");
    private static final Pattern HEX_ID = Pattern.compile("(?<![0-9a-fA-F])([0-9a-fA-F]{32})(?![0-9a-fA-F])");
    private static final Pattern UUID_ID = Pattern.compile(
            "(?<![0-9a-fA-F])([0-9a-fA-F]{8})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-([0-9a-fA-F]{12})(?![0-9a-fA-F])");
    private static final Pattern H1 = Pattern.compile("^#[ \\t]+(.*?)[ \\t#]*$");
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:.*", Pattern.DOTALL);
    private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*", Pattern.DOTALL);
    private static final Pattern TITLE_SUFFIX = Pattern.compile("^(.*?)\\s+(\"([^\"]*)\"|'([^']*)')$", Pattern.DOTALL);

    private NotionMarkdown() {
    }

    // ---------------------------------------------------------------- 이름·ID

    /** 파일 이름 줄기(확장자 제외)에서 제목과 32자리 hex id를 분리. */
    public record NameParts(String title, String id) {
    }

    public static NameParts parseName(String stem) {
        String s = stem == null ? "" : stem.strip();
        Matcher m = NAME_WITH_ID.matcher(s);
        if (m.matches()) {
            return new NameParts(m.group(1).strip(), m.group(2).toLowerCase(Locale.ROOT));
        }
        return new NameParts(s, null);
    }

    /** 문자열 안의 마지막 Notion id(32 hex 또는 UUID 형식)를 소문자 32 hex로. 없으면 null. */
    public static String findHexId(String s) {
        if (s == null) {
            return null;
        }
        String found = null;
        Matcher u = UUID_ID.matcher(s);
        int uuidEnd = -1;
        while (u.find()) {
            found = (u.group(1) + u.group(2) + u.group(3) + u.group(4) + u.group(5)).toLowerCase(Locale.ROOT);
            uuidEnd = u.end();
        }
        Matcher m = HEX_ID.matcher(s);
        while (m.find()) {
            if (m.end() > uuidEnd) {
                found = m.group(1).toLowerCase(Locale.ROOT);
            }
        }
        return found;
    }

    public static String clampTitle(String title) {
        String t = title == null ? "" : title.replaceAll("[\\r\\n\\t]+", " ").strip();
        if (t.isEmpty()) {
            t = "제목 없음";
        }
        if (t.length() > MAX_TITLE_LENGTH) {
            int end = MAX_TITLE_LENGTH;
            if (Character.isHighSurrogate(t.charAt(end - 1))) {
                end--;
            }
            t = t.substring(0, end).strip();
        }
        return t;
    }

    // ---------------------------------------------------------------- 본문

    public record Heading(String title, String body) {
    }

    public static String stripBom(String s) {
        if (s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s;
    }

    public static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    /** 첫 번째 비어 있지 않은 줄이 "# 제목"이면 제목으로 떼어내고 본문에서 제거. */
    public static Heading extractHeading(String content) {
        String text = normalizeNewlines(stripBom(content == null ? "" : content));
        int pos = 0;
        int n = text.length();
        while (pos < n) {
            int eol = text.indexOf('\n', pos);
            if (eol < 0) {
                eol = n;
            }
            String line = text.substring(pos, eol);
            if (line.isBlank()) {
                pos = eol + 1;
                continue;
            }
            Matcher m = H1.matcher(line.strip());
            if (!m.matches()) {
                return new Heading(null, text);
            }
            String title = m.group(1).strip();
            int rest = Math.min(eol + 1, n);
            while (rest < n) {
                int next = text.indexOf('\n', rest);
                if (next < 0) {
                    next = n;
                }
                if (!text.substring(rest, next).isBlank()) {
                    break;
                }
                rest = Math.min(next + 1, n);
            }
            return new Heading(title.isEmpty() ? null : title, text.substring(rest));
        }
        return new Heading(null, text);
    }

    /** Notion 콜아웃 &lt;aside&gt; ... &lt;/aside&gt; 를 마크다운 인용문으로. */
    public static String convertAsides(String content) {
        String text = normalizeNewlines(content);
        if (!text.contains("<aside")) {
            return text;
        }
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length() + 64);
        int depth = 0;
        boolean inFence = false;
        boolean first = true;
        for (String line : lines) {
            String t = line.strip();
            List<String> emit = new ArrayList<>(2);
            if (!inFence && t.startsWith("<aside") && t.indexOf('>') > 0
                    && (t.length() == 6 || t.charAt(6) == '>' || Character.isWhitespace(t.charAt(6)))) {
                depth++;
                String rest = t.substring(t.indexOf('>') + 1);
                boolean closes = false;
                if (rest.strip().endsWith("</aside>")) {
                    rest = rest.strip();
                    rest = rest.substring(0, rest.length() - "</aside>".length());
                    closes = true;
                }
                if (!rest.isBlank()) {
                    emit.add(quotePrefix(depth) + rest.strip());
                }
                if (closes) {
                    depth--;
                    if (depth == 0) {
                        emit.add("");
                    }
                }
            } else if (!inFence && depth > 0 && t.endsWith("</aside>")) {
                String before = t.substring(0, t.length() - "</aside>".length());
                if (!before.isBlank()) {
                    emit.add(quotePrefix(depth) + before.strip());
                }
                depth--;
                if (depth == 0) {
                    emit.add("");
                }
            } else {
                if (t.startsWith("```") || t.startsWith("~~~")) {
                    inFence = !inFence;
                }
                if (depth > 0) {
                    emit.add(line.isBlank() ? quotePrefix(depth).stripTrailing() : quotePrefix(depth) + line);
                } else {
                    emit.add(line);
                }
            }
            for (String e : emit) {
                if (!first) {
                    out.append('\n');
                }
                out.append(e);
                first = false;
            }
        }
        return out.toString();
    }

    private static String quotePrefix(int depth) {
        return "> ".repeat(depth);
    }

    public static String truncate(String s, int max) {
        if (s.length() <= max) {
            return s;
        }
        int end = max;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    // ---------------------------------------------------------------- CSV

    /** RFC 4180 CSV 파서 (따옴표 안 쉼표/줄바꿈/"" 이스케이프, BOM 제거, CRLF/LF/CR). */
    public static List<List<String>> parseCsv(String input) {
        String s = stripBom(input == null ? "" : input);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldQuoted = false;
        boolean rowHasData = false;
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && s.charAt(i + 1) == '"') {
                        field.append('"');
                        i += 2;
                        continue;
                    }
                    inQuotes = false;
                } else {
                    field.append(c);
                }
                i++;
                continue;
            }
            if (c == '"' && field.length() == 0 && !fieldQuoted) {
                inQuotes = true;
                fieldQuoted = true;
                rowHasData = true;
                i++;
                continue;
            }
            if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
                fieldQuoted = false;
                rowHasData = true;
                i++;
                continue;
            }
            if (c == '\r' || c == '\n') {
                if (rowHasData || field.length() > 0) {
                    row.add(field.toString());
                    rows.add(row);
                }
                row = new ArrayList<>();
                field.setLength(0);
                fieldQuoted = false;
                rowHasData = false;
                if (c == '\r' && i + 1 < n && s.charAt(i + 1) == '\n') {
                    i++;
                }
                i++;
                continue;
            }
            field.append(c);
            rowHasData = true;
            i++;
        }
        if (rowHasData || field.length() > 0) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }

    public static String escapeTableCell(String cell) {
        String c = cell == null ? "" : cell;
        c = c.replace("\r\n", "\n").replace('\r', '\n').strip();
        c = c.replace("|", "\\|").replace("\n", "<br>");
        return c.isEmpty() ? " " : c;
    }

    public static String csvToMarkdownTable(List<List<String>> rows) {
        if (rows.isEmpty()) {
            return "";
        }
        int cols = 0;
        for (List<String> r : rows) {
            cols = Math.max(cols, r.size());
        }
        if (cols == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        appendRow(sb, rows.get(0), cols);
        sb.append('|');
        for (int c = 0; c < cols; c++) {
            sb.append(" --- |");
        }
        sb.append('\n');
        for (int r = 1; r < rows.size(); r++) {
            appendRow(sb, rows.get(r), cols);
        }
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, List<String> row, int cols) {
        sb.append('|');
        for (int c = 0; c < cols; c++) {
            String cell = c < row.size() ? row.get(c) : "";
            sb.append(' ').append(escapeTableCell(cell)).append(" |");
        }
        sb.append('\n');
    }

    // ---------------------------------------------------------------- 파일 형식

    /** 매직 바이트로 png/jpeg/gif/webp 판별. 해당 없으면 null. */
    public static String sniffImageType(byte[] b) {
        if (b == null || b.length < 12) {
            return null;
        }
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8') {
            return "image/gif";
        }
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    // ---------------------------------------------------------------- 경로

    public static String nfc(String s) {
        return Normalizer.isNormalized(s, Normalizer.Form.NFC) ? s : Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    /** zip 항목 이름이 안전한지 (절대경로, 드라이브 문자, .. 구간, NUL 거부). */
    public static boolean isSafeEntryName(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0) {
            return false;
        }
        String p = raw.replace('\\', '/');
        if (p.startsWith("/") || DRIVE.matcher(p).matches()) {
            return false;
        }
        for (String seg : p.split("/")) {
            if (seg.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /** 경로를 '/' 구분, "."/빈 구간 제거, ".." 처리, NFC 정규화. 루트 밖으로 나가면 null. */
    public static String normalizePath(String path) {
        if (path == null) {
            return null;
        }
        Deque<String> stack = new ArrayDeque<>();
        for (String seg : path.replace('\\', '/').split("/")) {
            if (seg.isEmpty() || seg.equals(".")) {
                continue;
            }
            if (seg.equals("..")) {
                if (stack.isEmpty()) {
                    return null;
                }
                stack.removeLast();
                continue;
            }
            stack.addLast(seg);
        }
        if (stack.isEmpty()) {
            return null;
        }
        return nfc(String.join("/", stack));
    }

    public static String parentDir(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    public static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    public static String extension(String path) {
        String name = fileName(path);
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static String stem(String path) {
        String name = fileName(path);
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? name : name.substring(0, dot);
    }

    /** %XX 디코딩 (UTF-8). '+'는 그대로 둠. 잘못된 %는 글자 그대로. */
    public static String percentDecode(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < n && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                out.write((hex(s.charAt(i + 1)) << 4) | hex(s.charAt(i + 2)));
                i += 3;
                continue;
            }
            int cp = s.codePointAt(i);
            byte[] b = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
            out.write(b, 0, b.length);
            i += Character.charCount(cp);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    public static boolean isExternal(String dest) {
        String d = dest.strip();
        return d.startsWith("//") || d.startsWith("#") || SCHEME.matcher(d).matches();
    }

    public static boolean isNotionUrl(String dest) {
        String d = dest.strip().toLowerCase(Locale.ROOT);
        return d.matches("^https?://([a-z0-9-]+\\.)*notion\\.(so|site|com)(/.*)?$");
    }

    /** 링크 대상(URL 인코딩된 상대경로)을 md 파일 폴더 기준으로 풀어 zip 안 경로로. 외부 링크·탈출 경로는 null. */
    public static String resolveLink(String baseDir, String destination) {
        if (destination == null) {
            return null;
        }
        String d = destination.strip();
        if (d.startsWith("<") && d.endsWith(">") && d.length() >= 2) {
            d = d.substring(1, d.length() - 1).strip();
        }
        if (d.isEmpty() || isExternal(d)) {
            return null;
        }
        int hash = d.indexOf('#');
        if (hash >= 0) {
            d = d.substring(0, hash);
        }
        int q = d.indexOf('?');
        if (q >= 0) {
            d = d.substring(0, q);
        }
        if (d.isEmpty()) {
            return null;
        }
        d = percentDecode(d).replace('\\', '/');
        if (d.startsWith("/") || DRIVE.matcher(d).matches()) {
            return null;
        }
        String base = baseDir == null ? "" : baseDir;
        return normalizePath(base.isEmpty() ? d : base + "/" + d);
    }

    // ---------------------------------------------------------------- 링크 스캐너

    /**
     * 마크다운 링크/이미지 한 개.
     * text: 대괄호 안 글자(중첩 링크는 이미 처리된 상태), inside: 괄호 안 원문.
     */
    public record MdLink(boolean image, String text, String destination, String title, String inside) {

        public String withDestination(String newDestination, boolean asImage) {
            StringBuilder sb = new StringBuilder();
            if (asImage) {
                sb.append('!');
            }
            sb.append('[').append(text).append("](").append(newDestination);
            if (title != null) {
                sb.append(" \"").append(title.replace("\"", "'")).append('"');
            }
            sb.append(')');
            return sb.toString();
        }

        public String original() {
            return (image ? "!" : "") + "[" + text + "](" + inside + ")";
        }
    }

    /**
     * 본문 안의 [text](dest), ![alt](dest)를 찾아 handler 결과로 바꿈 (null이면 그대로).
     * 펜스 코드 블록과 인라인 코드 안은 건드리지 않음. 링크 글자 안의 이미지도 처리.
     */
    public static String rewriteLinks(String content, Function<MdLink, String> handler) {
        if (content == null || content.isEmpty() || content.indexOf('[') < 0) {
            return content;
        }
        StringBuilder out = new StringBuilder(content.length() + 64);
        int n = content.length();
        int i = 0;
        while (i < n) {
            boolean lineStart = i == 0 || content.charAt(i - 1) == '\n';
            if (lineStart) {
                int fenceEnd = fencedBlockEnd(content, i);
                if (fenceEnd > i) {
                    out.append(content, i, fenceEnd);
                    i = fenceEnd;
                    continue;
                }
            }
            char c = content.charAt(i);
            if (c == '\\' && i + 1 < n) {
                out.append(c).append(content.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '`') {
                int run = 0;
                while (i + run < n && content.charAt(i + run) == '`') {
                    run++;
                }
                int close = findBacktickRun(content, i + run, run);
                if (close >= 0) {
                    out.append(content, i, close + run);
                    i = close + run;
                } else {
                    out.append(content, i, i + run);
                    i += run;
                }
                continue;
            }
            if (c == '[' || (c == '!' && i + 1 < n && content.charAt(i + 1) == '[')) {
                ParsedLink parsed = tryParseLink(content, i);
                if (parsed != null) {
                    MdLink link = parsed.link();
                    if (!link.image()) {
                        String inner = rewriteLinks(link.text(), handler);
                        if (!inner.equals(link.text())) {
                            link = new MdLink(false, inner, link.destination(), link.title(), link.inside());
                        }
                    }
                    String replacement = handler.apply(link);
                    out.append(replacement != null ? replacement : link.original());
                    i = parsed.end();
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private record ParsedLink(MdLink link, int end) {
    }

    private static int fencedBlockEnd(String s, int lineStart) {
        int n = s.length();
        int j = lineStart;
        int spaces = 0;
        while (j < n && s.charAt(j) == ' ' && spaces < 3) {
            j++;
            spaces++;
        }
        if (j >= n) {
            return -1;
        }
        char f = s.charAt(j);
        if (f != '`' && f != '~') {
            return -1;
        }
        int count = 0;
        while (j + count < n && s.charAt(j + count) == f) {
            count++;
        }
        if (count < 3) {
            return -1;
        }
        int lineEnd = s.indexOf('\n', j);
        if (lineEnd < 0) {
            return n;
        }
        if (f == '`' && s.substring(j + count, lineEnd).indexOf('`') >= 0) {
            return -1;
        }
        int pos = lineEnd + 1;
        while (pos < n) {
            int eol = s.indexOf('\n', pos);
            if (eol < 0) {
                eol = n;
            }
            String line = s.substring(pos, eol).strip();
            int k = 0;
            while (k < line.length() && line.charAt(k) == f) {
                k++;
            }
            if (k >= count && line.substring(k).isBlank()) {
                return Math.min(eol + 1, n);
            }
            pos = eol + 1;
        }
        return n;
    }

    private static int findBacktickRun(String s, int from, int run) {
        int n = s.length();
        int i = from;
        while (i < n) {
            if (s.charAt(i) == '`') {
                int r = 0;
                while (i + r < n && s.charAt(i + r) == '`') {
                    r++;
                }
                if (r == run) {
                    return i;
                }
                i += r;
                continue;
            }
            if (s.charAt(i) == '\n' && i + 1 < n && s.charAt(i + 1) == '\n') {
                return -1;
            }
            i++;
        }
        return -1;
    }

    private static ParsedLink tryParseLink(String s, int start) {
        int n = s.length();
        boolean image = s.charAt(start) == '!';
        int open = image ? start + 1 : start;
        int depth = 0;
        int j = open;
        for (; j < n; j++) {
            char ch = s.charAt(j);
            if (ch == '\\') {
                j++;
                continue;
            }
            if (ch == '[') {
                depth++;
            } else if (ch == ']') {
                depth--;
                if (depth == 0) {
                    break;
                }
            } else if (ch == '\n' && j + 1 < n && s.charAt(j + 1) == '\n') {
                return null;
            }
        }
        if (j >= n || j + 1 >= n || s.charAt(j + 1) != '(') {
            return null;
        }
        String text = s.substring(open + 1, j);
        int insideStart = j + 2;
        int k = insideStart;
        String destination;
        String title = null;
        while (k < n && (s.charAt(k) == ' ' || s.charAt(k) == '\t')) {
            k++;
        }
        if (k < n && s.charAt(k) == '<') {
            int gt = k + 1;
            while (gt < n && s.charAt(gt) != '>' && s.charAt(gt) != '\n') {
                gt++;
            }
            if (gt >= n || s.charAt(gt) != '>') {
                return null;
            }
            destination = s.substring(k + 1, gt);
            int close = gt + 1;
            while (close < n && s.charAt(close) != ')' && s.charAt(close) != '\n') {
                close++;
            }
            if (close >= n || s.charAt(close) != ')') {
                return null;
            }
            String rest = s.substring(gt + 1, close).strip();
            if (!rest.isEmpty()) {
                title = unquote(rest);
            }
            String inside = s.substring(insideStart, close);
            return new ParsedLink(new MdLink(image, text, destination, title, inside), close + 1);
        }
        int pdepth = 0;
        while (k < n) {
            char ch = s.charAt(k);
            if (ch == '\n') {
                return null;
            }
            if (ch == '\\' && k + 1 < n) {
                k += 2;
                continue;
            }
            if (ch == '(') {
                pdepth++;
            } else if (ch == ')') {
                if (pdepth == 0) {
                    break;
                }
                pdepth--;
            }
            k++;
        }
        if (k >= n) {
            return null;
        }
        String inside = s.substring(insideStart, k);
        String raw = inside.strip();
        Matcher tm = TITLE_SUFFIX.matcher(raw);
        if (tm.matches()) {
            destination = tm.group(1).strip();
            title = tm.group(3) != null ? tm.group(3) : tm.group(4);
        } else {
            destination = raw;
        }
        return new ParsedLink(new MdLink(image, text, destination, title, inside), k + 1);
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
