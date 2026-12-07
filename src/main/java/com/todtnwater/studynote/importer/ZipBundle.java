package com.todtnwater.studynote.importer;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Notion 내보내기 zip(바깥 zip 안에 Part zip들이 한 단계 들어 있을 수 있음)을 하나의 가상 폴더처럼 다룸.
 * 항목 경로는 '/' 구분 + NFC 정규화. 위험한 이름은 건너뜀. 압축 폭탄 방지 한도 적용. (Spring 의존 없음)
 */
public final class ZipBundle implements Closeable {

    public static final long MAX_TOTAL_BYTES = 5L * 1024 * 1024 * 1024;
    public static final int MAX_ENTRIES = 100_000;

    private static final Pattern PART_NAME = Pattern.compile("(?i)ExportBlock-.*Part-\\d+\\.zip");

    private record Ref(ZipFile zip, ZipEntry entry) {
    }

    private final List<ZipFile> zips = new ArrayList<>();
    private final List<Path> tempFiles = new ArrayList<>();
    private final Map<String, Ref> entries = new LinkedHashMap<>();
    private final Map<String, String> lowerIndex = new HashMap<>();
    private final Consumer<String> warn;
    private long declaredTotal;
    private long bytesRead;
    private int entryCount;

    private ZipBundle(Consumer<String> warn) {
        this.warn = warn;
    }

    /**
     * @param zipPath 업로드된 zip
     * @param tempDir 안쪽 Part zip을 풀어 둘 폴더 (닫을 때 만든 파일은 지움)
     */
    public static ZipBundle open(Path zipPath, Path tempDir, Consumer<String> warn) {
        ZipBundle bundle = new ZipBundle(warn);
        try {
            bundle.load(zipPath, tempDir);
            return bundle;
        } catch (RuntimeException e) {
            bundle.close();
            throw e;
        }
    }

    private void load(Path zipPath, Path tempDir) {
        ZipFile outer = openZip(zipPath);
        List<ZipEntry> accepted = new ArrayList<>();
        List<String> names = new ArrayList<>();
        boolean hasPageFiles = false;
        for (ZipEntry e : listEntries(outer)) {
            String name = acceptName(e);
            if (name == null) {
                continue;
            }
            accepted.add(e);
            names.add(name);
            String ext = NotionMarkdown.extension(name);
            if (ext.equals("md") || ext.equals("csv")) {
                hasPageFiles = true;
            }
        }
        // 안쪽 zip을 내보내기 조각으로 보는 경우: 루트에 있고 ExportBlock-...-Part-N.zip 이름,
        // 또는 바깥 zip에 .md/.csv가 하나도 없을 때 루트의 zip. 그 밖의 zip은 일반 첨부파일.
        List<ZipEntry> parts = new ArrayList<>();
        for (int i = 0; i < accepted.size(); i++) {
            String name = names.get(i);
            boolean rootZip = name.indexOf('/') < 0 && name.toLowerCase(Locale.ROOT).endsWith(".zip");
            if (rootZip && (PART_NAME.matcher(name).matches() || !hasPageFiles)) {
                parts.add(accepted.get(i));
            } else {
                register(name, outer, accepted.get(i));
            }
        }
        for (ZipEntry part : parts) {
            Path tmp;
            try {
                tmp = Files.createTempFile(tempDir, "notion-part-", ".zip");
            } catch (IOException ex) {
                throw new NotionImportException("임시 파일을 만들 수 없습니다", ex);
            }
            tempFiles.add(tmp);
            try (InputStream in = outer.getInputStream(part); OutputStream out = Files.newOutputStream(tmp)) {
                copyCounted(in, out, Long.MAX_VALUE);
            } catch (IOException ex) {
                throw new NotionImportException("안쪽 zip을 풀 수 없습니다: " + part.getName(), ex);
            }
            ZipFile inner = openZip(tmp);
            for (ZipEntry e : listEntries(inner)) {
                String name = acceptName(e);
                if (name != null) {
                    register(name, inner, e);
                }
            }
        }
    }

    private ZipFile openZip(Path path) {
        // UTF-8 플래그가 있는 항목은 어느 쪽이든 UTF-8로 읽힘. 플래그 없는 항목 이름이 UTF-8로 깨지면
        // JDK가 생성자에서 ZipException("invalid CEN header (bad entry name)")을 던지므로 그때 MS949로 다시 엶.
        ZipFile zf = null;
        try {
            zf = new ZipFile(path.toFile(), StandardCharsets.UTF_8);
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                en.nextElement().getName();
            }
            zips.add(zf);
            return zf;
        } catch (IOException | IllegalArgumentException utf8Failed) {
            closeQuietly(zf);
        }
        ZipFile cp = null;
        try {
            cp = new ZipFile(path.toFile(), Charset.forName("MS949"));
            Enumeration<? extends ZipEntry> en = cp.entries();
            while (en.hasMoreElements()) {
                en.nextElement().getName();
            }
            zips.add(cp);
            return cp;
        } catch (ZipException e) {
            closeQuietly(cp);
            throw new NotionImportException("올바른 zip 파일이 아닙니다", e);
        } catch (IOException e) {
            closeQuietly(cp);
            throw new NotionImportException("zip 파일을 열 수 없습니다", e);
        } catch (IllegalArgumentException e) {
            closeQuietly(cp);
            throw new NotionImportException("zip 파일 이름 인코딩을 읽을 수 없습니다", e);
        }
    }

    private List<ZipEntry> listEntries(ZipFile zf) {
        List<ZipEntry> list = new ArrayList<>();
        Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            entryCount++;
            if (entryCount > MAX_ENTRIES) {
                throw new NotionImportException("zip 안 파일 수가 " + MAX_ENTRIES + "개를 넘습니다");
            }
            if (e.getSize() > 0) {
                declaredTotal += e.getSize();
                if (declaredTotal > MAX_TOTAL_BYTES) {
                    throw new NotionImportException("압축을 풀면 5GB를 넘습니다");
                }
            }
            list.add(e);
        }
        return list;
    }

    /** 디렉터리·잡파일·위험한 이름이면 null. */
    private String acceptName(ZipEntry e) {
        if (e.isDirectory()) {
            return null;
        }
        String raw = e.getName();
        if (!NotionMarkdown.isSafeEntryName(raw)) {
            warn.accept("안전하지 않은 경로라 건너뜀: " + raw);
            return null;
        }
        String name = NotionMarkdown.normalizePath(raw);
        if (name == null) {
            return null;
        }
        if (name.startsWith("__MACOSX/") || name.equals("__MACOSX")) {
            return null;
        }
        String file = NotionMarkdown.fileName(name);
        if (file.equals(".DS_Store") || file.equals("Thumbs.db") || file.startsWith("._")) {
            return null;
        }
        return name;
    }

    private void register(String name, ZipFile zf, ZipEntry e) {
        if (entries.containsKey(name)) {
            warn.accept("중복된 경로는 처음 것만 사용: " + name);
            return;
        }
        entries.put(name, new Ref(zf, e));
        lowerIndex.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
    }

    public Set<String> paths() {
        return Collections.unmodifiableSet(entries.keySet());
    }

    /** 정확히 일치 → NFC → 대소문자 무시 순으로 찾아 실제 경로를 돌려줌. 없으면 null. */
    public String canonical(String path) {
        if (path == null) {
            return null;
        }
        if (entries.containsKey(path)) {
            return path;
        }
        String n = NotionMarkdown.nfc(path);
        if (entries.containsKey(n)) {
            return n;
        }
        return lowerIndex.get(n.toLowerCase(Locale.ROOT));
    }

    public long declaredSize(String path) {
        Ref ref = entries.get(path);
        return ref == null ? -1 : ref.entry().getSize();
    }

    public int entryCount() {
        return entryCount;
    }

    public long bytesRead() {
        return bytesRead;
    }

    /** 최대 maxBytes까지 읽음. 더 길면 null (호출 측에서 "너무 큼" 처리). */
    public byte[] readAtMost(String path, long maxBytes) {
        Ref ref = entries.get(path);
        if (ref == null) {
            return null;
        }
        long limit = maxBytes + 1;
        long initial = Math.min(Math.max(ref.entry().getSize(), 1024), Math.min(limit, 64L * 1024 * 1024));
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) initial);
        try (InputStream in = ref.zip().getInputStream(ref.entry())) {
            long n = copyCounted(in, out, limit);
            if (n > maxBytes) {
                return null;
            }
        } catch (IOException ex) {
            throw new NotionImportException("zip 항목을 읽을 수 없습니다: " + path, ex);
        }
        return out.toByteArray();
    }

    /** 앞에서 maxBytes까지만 읽어 UTF-8 문자열로 (BOM 제거). truncated[0]에 잘렸는지 기록. */
    public String readText(String path, int maxBytes, boolean[] truncated) {
        Ref ref = entries.get(path);
        if (ref == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 1024 * 1024));
        boolean cut;
        try (InputStream in = ref.zip().getInputStream(ref.entry())) {
            long n = copyCounted(in, out, (long) maxBytes + 1);
            cut = n > maxBytes;
        } catch (IOException ex) {
            throw new NotionImportException("zip 항목을 읽을 수 없습니다: " + path, ex);
        }
        byte[] bytes = out.toByteArray();
        int len = Math.min(bytes.length, maxBytes);
        if (truncated != null && truncated.length > 0) {
            truncated[0] = cut;
        }
        return NotionMarkdown.stripBom(new String(bytes, 0, len, StandardCharsets.UTF_8));
    }

    /** limit 바이트까지 복사하고 복사한 양을 돌려줌. 전체 해제량이 5GB를 넘으면 중단. */
    private long copyCounted(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        while (total < limit) {
            int want = (int) Math.min(buf.length, limit - total);
            int r = in.read(buf, 0, want);
            if (r < 0) {
                break;
            }
            bytesRead += r;
            if (bytesRead > MAX_TOTAL_BYTES) {
                throw new NotionImportException("압축 해제 용량이 5GB를 넘어 중단했습니다");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new NotionImportException("가져오기가 중단되었습니다");
            }
            out.write(buf, 0, r);
            total += r;
        }
        return total;
    }

    @Override
    public void close() {
        for (ZipFile zf : zips) {
            closeQuietly(zf);
        }
        zips.clear();
        for (Path p : tempFiles) {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
                // 임시 폴더는 호출 측에서 한 번 더 정리
            }
        }
        tempFiles.clear();
    }

    private static void closeQuietly(ZipFile zf) {
        if (zf == null) {
            return;
        }
        try {
            zf.close();
        } catch (IOException ignored) {
            // 닫기 실패는 무시
        }
    }
}
