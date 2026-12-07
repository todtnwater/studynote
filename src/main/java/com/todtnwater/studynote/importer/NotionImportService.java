package com.todtnwater.studynote.importer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Matcher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.StorageService;
import com.todtnwater.studynote.page.Page;
import com.todtnwater.studynote.page.PageRepository;
import com.todtnwater.studynote.upload.UploadFile;
import com.todtnwater.studynote.upload.UploadFileRepository;
import com.todtnwater.studynote.upload.UploadService;

/**
 * Notion "Markdown &amp; CSV" 내보내기 zip을 페이지로 가져옴.
 * 요청 스레드: 검증 + 임시 파일 복사 + 작업 등록. 백그라운드 스레드: zip 해석 → 페이지 생성(1차) → 본문/링크/파일(2차).
 */
@Service
public class NotionImportService {

    private static final Logger log = LoggerFactory.getLogger(NotionImportService.class);

    public static final long MAX_ZIP_BYTES = 1024L * 1024 * 1024;
    public static final int MAX_CONTENT_LENGTH = 2_000_000;
    private static final int MAX_MD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_CSV_BYTES = 16 * 1024 * 1024;
    private static final int TITLE_PREFIX_BYTES = 16 * 1024;
    private static final int MAX_RUNNING_PER_USER = 2;
    private static final int DELETE_BATCH = 1000;

    private static final Map<String, String> IMAGE_EXTENSIONS = Map.of(
            "image/png", "png",
            "image/jpeg", "jpg",
            "image/gif", "gif",
            "image/webp", "webp");

    /** 이미지가 아닌 첨부는 항상 이 형식으로 저장 (/files/{id}가 같은 출처에서 실행되는 일 방지). */
    private static final String ATTACHMENT_CONTENT_TYPE = "application/octet-stream";

    private final PageRepository pageRepository;
    private final UploadFileRepository uploadFileRepository;
    private final StorageService storageService;
    private final ImportStatusStore statusStore;
    private final NotionImportExecutor executor;
    private final TransactionTemplate transactionTemplate;

    public NotionImportService(PageRepository pageRepository,
                               UploadFileRepository uploadFileRepository,
                               StorageService storageService,
                               ImportStatusStore statusStore,
                               NotionImportExecutor executor,
                               PlatformTransactionManager transactionManager) {
        this.pageRepository = pageRepository;
        this.uploadFileRepository = uploadFileRepository;
        this.storageService = storageService;
        this.statusStore = statusStore;
        this.executor = executor;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ 요청 스레드

    public String start(Long userId, MultipartFile file, Long parentId) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "파일이 비어 있습니다");
        }
        String name = file.getOriginalFilename();
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "zip 파일만 가져올 수 있습니다");
        }
        if (file.getSize() > MAX_ZIP_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "zip 파일은 1GB 이하만 가져올 수 있습니다");
        }
        if (parentId != null) {
            pageRepository.findByIdAndUserId(parentId, userId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "페이지를 찾을 수 없습니다"));
        }
        if (statusStore.countRunning(userId) >= MAX_RUNNING_PER_USER) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "이미 진행 중인 가져오기가 있습니다. 끝난 뒤 다시 시도하세요");
        }

        Path temp;
        try {
            temp = Files.createTempFile("studynote-notion-", ".zip");
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "임시 파일을 만들 수 없습니다");
        }
        try {
            file.transferTo(temp);
        } catch (IOException | RuntimeException e) {
            deleteQuietly(temp);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "업로드한 파일을 저장하지 못했습니다");
        }
        if (!looksLikeZip(temp)) {
            deleteQuietly(temp);
            throw new ApiException(HttpStatus.BAD_REQUEST, "올바른 zip 파일이 아닙니다");
        }

        ImportStatus status = statusStore.create(userId);
        try {
            executor.submit(() -> run(status, userId, parentId, temp));
        } catch (RejectedExecutionException e) {
            deleteQuietly(temp);
            statusStore.remove(status.getId());
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "지금은 가져오기를 시작할 수 없습니다");
        }
        log.info("Notion 가져오기 시작: importId={}, userId={}", status.getId(), userId);
        return status.getId();
    }

    public ImportStatus.ImportStatusResponse status(Long userId, String importId) {
        return statusStore.get(userId, importId).snapshot();
    }

    private static boolean looksLikeZip(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] head = in.readNBytes(4);
            return head.length == 4 && head[0] == 'P' && head[1] == 'K'
                    && ((head[2] == 3 && head[3] == 4) || (head[2] == 5 && head[3] == 6));
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 백그라운드 스레드

    /** 실패 시 지울 것들. */
    private static final class Tracking {
        final List<Long> pageIds = new ArrayList<>();
        final List<Long> uploadIds = new ArrayList<>();
        final List<String> storedPaths = new ArrayList<>();
    }

    private void run(ImportStatus status, Long userId, Long parentId, Path zipPath) {
        Path workDir = null;
        Tracking track = new Tracking();
        try {
            workDir = Files.createTempDirectory("studynote-notion-work-");
            try (ZipBundle bundle = ZipBundle.open(zipPath, workDir, status::addWarning)) {
                List<Long> rootIds = doImport(status, userId, parentId, bundle, track);
                status.done(rootIds);
                log.info("Notion 가져오기 완료: importId={}, pages={}, files={}",
                        status.getId(), track.pageIds.size(), track.uploadIds.size());
            }
        } catch (NotionImportException e) {
            log.warn("Notion 가져오기 실패: importId={}, {}", status.getId(), e.getMessage());
            // 종료 인터럽트가 남아 있으면 커넥션 풀이 즉시 실패해 정리가 안 되므로 플래그를 지우고 정리
            Thread.interrupted();
            cleanup(userId, track);
            status.setPagesCreated(0);
            status.fail(e.getMessage());
        } catch (Throwable t) {
            log.error("Notion 가져오기 오류: importId={}", status.getId(), t);
            Thread.interrupted();
            cleanup(userId, track);
            status.setPagesCreated(0);
            status.fail("가져오기 중 오류가 발생했습니다");
        } finally {
            deleteQuietly(zipPath);
            deleteRecursively(workDir);
        }
    }

    private List<Long> doImport(ImportStatus status, Long userId, Long parentId, ZipBundle bundle, Tracking track) {
        Set<String> paths = bundle.paths();
        NotionTree tree = NotionTree.build(paths, status::addWarning);
        if (tree.isEmpty()) {
            boolean html = false;
            for (String p : paths) {
                if (NotionMarkdown.extension(p).equals("html")) {
                    html = true;
                    break;
                }
            }
            throw new NotionImportException(html
                    ? "HTML 형식 내보내기입니다. Notion에서 'Markdown & CSV' 형식으로 다시 내보내 주세요"
                    : "zip 안에 가져올 페이지(.md/.csv)가 없습니다");
        }

        // 제목: .md 첫 줄의 "# 제목" 우선
        for (NotionTree.Node node : tree.breadthFirst()) {
            checkInterrupted();
            if (node.mdPath() != null) {
                String head = bundle.readText(node.mdPath(), TITLE_PREFIX_BYTES, null);
                NotionMarkdown.Heading heading = NotionMarkdown.extractHeading(head == null ? "" : head);
                if (heading.title() != null) {
                    node.setTitle(NotionMarkdown.clampTitle(heading.title()));
                }
            }
        }
        tree.sortByTitle();
        List<NotionTree.Node> order = tree.breadthFirst();

        // 1차: 페이지 전부 생성 (한 트랜잭션)
        transactionTemplate.executeWithoutResult(tx -> createPages(status, userId, parentId, tree, order, track));

        // 2차: 본문 + 파일 + 링크 (페이지마다 트랜잭션)
        Map<String, NotionLinkRewriter.StoredFile> fileCache = new HashMap<>();
        for (NotionTree.Node node : order) {
            checkInterrupted();
            if (node.kind() == NotionTree.Kind.FOLDER) {
                continue;
            }
            fillContent(status, userId, node, tree, bundle, fileCache, track);
        }

        List<Long> rootIds = new ArrayList<>();
        for (NotionTree.Node root : tree.roots()) {
            rootIds.add(root.pageId());
        }
        return rootIds;
    }

    private void createPages(ImportStatus status, Long userId, Long parentId, NotionTree tree,
                             List<NotionTree.Node> order, Tracking track) {
        List<Page> existing = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(userId);
        int maxOrder = -1;
        boolean parentFound = parentId == null;
        for (Page p : existing) {
            if (parentId != null && parentId.equals(p.getId())) {
                parentFound = true;
            }
            if (Objects.equals(p.getParentId(), parentId) && p.getSortOrder() > maxOrder) {
                maxOrder = p.getSortOrder();
            }
        }
        if (!parentFound) {
            throw new NotionImportException("가져올 위치의 페이지가 삭제되었습니다");
        }
        int sort = maxOrder + 1;
        for (NotionTree.Node root : tree.roots()) {
            savePage(status, userId, parentId, root, sort++, track);
        }
        for (NotionTree.Node node : order) {
            checkInterrupted();
            List<NotionTree.Node> children = node.children();
            for (int i = 0; i < children.size(); i++) {
                savePage(status, userId, node.pageId(), children.get(i), i, track);
            }
        }
    }

    private void savePage(ImportStatus status, Long userId, Long parentId, NotionTree.Node node, int sortOrder,
                          Tracking track) {
        Page page = new Page(userId, parentId, NotionMarkdown.clampTitle(node.title()), sortOrder);
        page = pageRepository.save(page);
        node.setPageId(page.getId());
        track.pageIds.add(page.getId());
        status.addPagesCreated(1);
    }

    private void fillContent(ImportStatus status, Long userId, NotionTree.Node node, NotionTree tree,
                             ZipBundle bundle, Map<String, NotionLinkRewriter.StoredFile> fileCache, Tracking track) {
        String content = buildContent(status, node, bundle);
        String baseDir = node.baseDir();
        Map<String, NotionLinkRewriter.StoredFile> pending = new HashMap<>();
        List<String> storedHere = new ArrayList<>();
        List<Long> uploadsHere = new ArrayList<>();
        try {
            transactionTemplate.executeWithoutResult(tx -> {
                LinkCallbacks cb = new LinkCallbacks(status, userId, tree, bundle, fileCache, pending, storedHere, uploadsHere);
                String rewritten = NotionLinkRewriter.rewrite(content, baseDir, cb);
                if (!cb.unresolved.isEmpty()) {
                    status.addWarning("'" + node.title() + "'의 링크 " + cb.unresolved.size()
                            + "개는 zip 안에서 대상을 찾지 못해 그대로 둠 (예: " + cb.unresolved.get(0) + ")");
                }
                rewritten = blockForeignFileRefs(rewritten, userId);
                if (rewritten.length() > MAX_CONTENT_LENGTH) {
                    status.addWarning("본문이 2,000,000자를 넘어 뒷부분을 잘라냄: " + node.title());
                    rewritten = NotionMarkdown.truncate(rewritten, MAX_CONTENT_LENGTH);
                }
                Page page = pageRepository.findById(node.pageId())
                        .orElseThrow(() -> new NotionImportException("가져오는 중에 페이지가 삭제되었습니다"));
                page.setContent(rewritten);
                page.setUpdatedAt(LocalDateTime.now());
                pageRepository.save(page);
            });
            fileCache.putAll(pending);
            track.uploadIds.addAll(uploadsHere);
            track.storedPaths.addAll(storedHere);
            status.addFilesStored(uploadsHere.size());
        } catch (NotionImportException e) {
            track.storedPaths.addAll(storedHere);
            throw e;
        } catch (RuntimeException e) {
            for (String p : storedHere) {
                storageService.deleteQuietly(p);
            }
            log.warn("Notion 가져오기 페이지 본문 실패: pageId={}", node.pageId(), e);
            status.addWarning("본문을 가져오지 못한 페이지(빈 페이지로 둠): " + node.title());
        }
    }

    /**
     * zip 본문에 그대로 적혀 있던 /files/{id} 중 가져오는 사람의 파일이 아닌 것은 주소를 깨뜨린다.
     * (본문에서 참조된 파일은 페이지 주인·팀원·공개 링크에 보이므로, 남의 파일 번호를 적어 넣어 빼내는 것을 막는다)
     */
    private String blockForeignFileRefs(String content, Long userId) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        Matcher m = UploadService.FILE_REF.matcher(content);
        Map<Long, Boolean> own = new HashMap<>();
        StringBuilder sb = new StringBuilder(content.length());
        while (m.find()) {
            boolean keep;
            try {
                Long id = Long.valueOf(m.group(1));
                keep = own.computeIfAbsent(id, k -> uploadFileRepository.findByIdAndUserId(k, userId).isPresent());
            } catch (NumberFormatException e) {
                keep = true;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(keep ? m.group() : "/blocked" + m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String buildContent(ImportStatus status, NotionTree.Node node, ZipBundle bundle) {
        StringBuilder sb = new StringBuilder();
        boolean[] cut = new boolean[1];
        if (node.mdPath() != null) {
            String text = bundle.readText(node.mdPath(), MAX_MD_BYTES, cut);
            if (cut[0]) {
                status.addWarning("본문 파일이 너무 커서 앞부분만 가져옴: " + node.title());
            }
            NotionMarkdown.Heading heading = NotionMarkdown.extractHeading(text == null ? "" : text);
            String body = NotionMarkdown.convertAsides(heading.body()).stripTrailing();
            sb.append(body);
        }
        if (node.csvPath() != null) {
            cut[0] = false;
            String csv = bundle.readText(node.csvPath(), MAX_CSV_BYTES, cut);
            if (cut[0]) {
                status.addWarning("데이터베이스 CSV가 너무 커서 앞부분만 가져옴: " + node.title());
            }
            String table = NotionMarkdown.csvToMarkdownTable(NotionMarkdown.parseCsv(csv == null ? "" : csv));
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(table.isEmpty() ? "*(빈 데이터베이스)*" : table.stripTrailing());
        }
        if (sb.length() > 0) {
            sb.append('\n');
        }
        return sb.toString();
    }

    private final class LinkCallbacks implements NotionLinkRewriter.Callbacks {

        private final ImportStatus status;
        private final Long userId;
        private final NotionTree tree;
        private final ZipBundle bundle;
        private final Map<String, NotionLinkRewriter.StoredFile> fileCache;
        private final Map<String, NotionLinkRewriter.StoredFile> pending;
        private final List<String> storedHere;
        private final List<Long> uploadsHere;
        private final List<String> unresolved = new ArrayList<>();

        LinkCallbacks(ImportStatus status, Long userId, NotionTree tree, ZipBundle bundle,
                      Map<String, NotionLinkRewriter.StoredFile> fileCache, Map<String, NotionLinkRewriter.StoredFile> pending,
                      List<String> storedHere, List<Long> uploadsHere) {
            this.status = status;
            this.userId = userId;
            this.tree = tree;
            this.bundle = bundle;
            this.fileCache = fileCache;
            this.pending = pending;
            this.storedHere = storedHere;
            this.uploadsHere = uploadsHere;
        }

        @Override
        public Long pageIdForPath(String path) {
            NotionTree.Node node = tree.findByPath(path);
            if (node == null) {
                node = tree.findByPath(bundle.canonical(path));
            }
            return node == null ? null : node.pageId();
        }

        @Override
        public Long pageIdForHexId(String hexId) {
            NotionTree.Node node = tree.findByHexId(hexId);
            return node == null ? null : node.pageId();
        }

        @Override
        public String existingFile(String path) {
            return bundle.canonical(path);
        }

        @Override
        public long fileSize(String path) {
            return bundle.declaredSize(path);
        }

        @Override
        public NotionLinkRewriter.StoredFile storeFile(String path) {
            NotionLinkRewriter.StoredFile cached = fileCache.get(path);
            if (cached == null) {
                cached = pending.get(path);
            }
            if (cached != null) {
                return cached;
            }
            byte[] bytes = bundle.readAtMost(path, NotionLinkRewriter.MAX_FILE_BYTES);
            String name = NotionMarkdown.fileName(path);
            if (bytes == null) {
                status.addWarning("50MB를 넘어 가져오지 않은 파일: " + name);
                return null;
            }
            String ext = NotionMarkdown.extension(path);
            String sniffed = NotionLinkRewriter.IMAGE_EXTENSIONS.contains(ext)
                    ? NotionMarkdown.sniffImageType(bytes) : null;
            if (NotionLinkRewriter.IMAGE_EXTENSIONS.contains(ext) && sniffed == null) {
                status.addWarning("이미지 확장자지만 내용이 이미지가 아니어서 첨부파일로 저장: " + name);
            }
            boolean image = sniffed != null;
            String category = image ? "images" : "attachments";
            String contentType = image ? sniffed : ATTACHMENT_CONTENT_TYPE;
            String storeExt = image ? IMAGE_EXTENSIONS.get(sniffed) : (ext.isEmpty() ? "bin" : ext);
            String storedPath = storageService.storeBytes(category, bytes, storeExt);
            storedHere.add(storedPath);
            String originalName = name.replaceAll("[\\r\\n]", "_");
            if (originalName.length() > 255) {
                originalName = originalName.substring(originalName.length() - 255);
            }
            UploadFile saved = uploadFileRepository.save(
                    new UploadFile(userId, storedPath, originalName, contentType, bytes.length));
            NotionLinkRewriter.StoredFile result = new NotionLinkRewriter.StoredFile(saved.getId(), image);
            pending.put(path, result);
            uploadsHere.add(saved.getId());
            return result;
        }

        @Override
        public void unresolved(String target) {
            unresolved.add(target);
        }

        @Override
        public void warn(String message) {
            status.addWarning(message);
        }
    }

    private void cleanup(Long userId, Tracking track) {
        try {
            transactionTemplate.executeWithoutResult(tx -> {
                for (int i = 0; i < track.pageIds.size(); i += DELETE_BATCH) {
                    List<Long> batch = track.pageIds.subList(i, Math.min(i + DELETE_BATCH, track.pageIds.size()));
                    pageRepository.detachRecordings(userId, batch);
                    pageRepository.deleteAllByIdInBatch(batch);
                }
                for (int i = 0; i < track.uploadIds.size(); i += DELETE_BATCH) {
                    List<Long> batch = track.uploadIds.subList(i, Math.min(i + DELETE_BATCH, track.uploadIds.size()));
                    uploadFileRepository.deleteAllByIdInBatch(batch);
                }
            });
        } catch (RuntimeException e) {
            log.error("Notion 가져오기 실패 후 정리 중 오류 (일부 페이지가 남았을 수 있음)", e);
        }
        for (String p : track.storedPaths) {
            storageService.deleteQuietly(p);
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new NotionImportException("서버가 종료되어 가져오기를 중단했습니다");
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("임시 파일 삭제 실패: {}", path);
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.deleteIfExists(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("임시 폴더 삭제 실패: {}", dir);
        }
    }
}
