package com.todtnwater.studynote.upload;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.page.Page;
import com.todtnwater.studynote.page.AccessLevel;
import com.todtnwater.studynote.common.StorageService;
import com.todtnwater.studynote.page.PageAccess;

@Service
public class UploadService {

    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    // 본문 안의 이미지 주소 /files/{id}. 앞에 단어 문자나 /가 붙은 것(다른 주소의 일부)은 제외
    public static final Pattern FILE_REF = Pattern.compile("(?<![\\w/])/files/(\\d+)(?!\\d)");

    private static final Map<String, String> EXTENSIONS = Map.of(
            "image/png", "png",
            "image/jpeg", "jpg",
            "image/gif", "gif",
            "image/webp", "webp");

    private static final String NOT_FOUND = "파일을 찾을 수 없습니다";
    private static final int IN_BATCH = 500;

    private final UploadFileRepository uploadFileRepository;
    private final StorageService storageService;
    private final PageAccess pageAccess;

    @PersistenceContext
    private EntityManager entityManager;

    public UploadService(UploadFileRepository uploadFileRepository, StorageService storageService,
                         PageAccess pageAccess) {
        this.uploadFileRepository = uploadFileRepository;
        this.storageService = storageService;
        this.pageAccess = pageAccess;
    }

    @Transactional
    public UploadFile storeImage(Long userId, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "파일이 비어 있습니다");
        }
        if (file.getSize() > MAX_IMAGE_BYTES) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "이미지는 10MB 이하만 올릴 수 있습니다");
        }
        String contentType = normalizeContentType(file.getContentType());
        String ext = EXTENSIONS.get(contentType);
        if (ext == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "png, jpg, gif, webp 이미지만 올릴 수 있습니다");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || originalName.isBlank()) {
            originalName = "image." + ext;
        }
        originalName = originalName.replaceAll("[\\r\\n]", "_");
        if (originalName.length() > 255) {
            originalName = originalName.substring(originalName.length() - 255);
        }
        String storedPath = storageService.store("images", file, ext);
        try {
            UploadFile entity = new UploadFile(userId, storedPath, originalName, contentType, file.getSize());
            return uploadFileRepository.save(entity);
        } catch (RuntimeException e) {
            storageService.deleteQuietly(storedPath);
            throw e;
        }
    }

    /** 올린 사람 본인만 (공개 공유 등 다른 검사를 이미 한 호출자는 loadReferenced 사용) */
    @Transactional(readOnly = true)
    public StoredImage load(Long userId, Long fileId) {
        UploadFile file = uploadFileRepository.findByIdAndUserId(fileId, userId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND));
        return toStored(file);
    }

    /** 호출자가 "공개 범위의 본문에서 참조됨"을 이미 확인한 파일 (올린 사람과 무관) */
    @Transactional(readOnly = true)
    public StoredImage loadReferenced(Long fileId) {
        UploadFile file = uploadFileRepository.findById(fileId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND));
        return toStored(file);
    }

    /**
     * 로그인 사용자가 보는 /files/{id}.
     * 올린 사람이거나, 이 파일을 참조(/files/{id} 정확히)하는 페이지 중 하나를 볼 수 있으면 허용.
     */
    @Transactional(readOnly = true)
    public StoredImage loadForViewer(Long userId, Long fileId) {
        UploadFile file = fileId == null ? null : uploadFileRepository.findById(fileId).orElse(null);
        if (file == null || !visibleTo(userId, file)) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return toStored(file);
    }

    /** 이 사용자가 이 파일을 볼 수 있는지 (없는 파일은 false) */
    @Transactional(readOnly = true)
    public boolean canView(Long userId, Long fileId) {
        UploadFile file = fileId == null ? null : uploadFileRepository.findById(fileId).orElse(null);
        return file != null && visibleTo(userId, file);
    }

    public static Set<Long> fileRefs(String content) {
        Set<Long> ids = new LinkedHashSet<>();
        if (content == null || content.isEmpty()) {
            return ids;
        }
        Matcher m = FILE_REF.matcher(content);
        while (m.find()) {
            try {
                ids.add(Long.valueOf(m.group(1)));
            } catch (NumberFormatException e) {
                // 너무 긴 숫자는 파일 id가 아니다
            }
        }
        return ids;
    }

    /**
     * 파일 F가 페이지 P에 "정당하게" 들어 있는지: F를 올린 사람이 P를 편집할 수 있어야 한다
     * (P의 주인이거나 P에 대해 편집 권한이 있는 팀원).
     * 이 조건이 없으면 남의 파일 번호를 내 페이지에 적어 넣는 것만으로 남의 파일을 열 수 있게 된다.
     */
    public boolean uploaderCanEdit(Long fileOwnerId, Long pageId, Long pageOwnerId) {
        if (fileOwnerId == null || pageId == null) {
            return false;
        }
        if (fileOwnerId.equals(pageOwnerId)) {
            return true;
        }
        return pageAccess.level(fileOwnerId, pageId).atLeast(AccessLevel.EDIT);
    }

    /** 이 사용자가 이 페이지에 이 파일을 새로 넣어도 되는지 (저장 시 검사) */
    @Transactional(readOnly = true)
    public boolean canReference(Long fileId, Long pageId, Long pageOwnerId) {
        UploadFile file = fileId == null ? null : uploadFileRepository.findById(fileId).orElse(null);
        return file != null && uploaderCanEdit(file.getUserId(), pageId, pageOwnerId);
    }

    /** pages 중 하나에 이 파일이 정당하게(uploaderCanEdit) 들어 있으면 true. 공개 링크용 */
    @Transactional(readOnly = true)
    public boolean legitimatelyReferenced(Long fileId, Iterable<Page> pages) {
        UploadFile file = fileId == null ? null : uploadFileRepository.findById(fileId).orElse(null);
        if (file == null) {
            return false;
        }
        for (Page p : pages) {
            if (fileRefs(p.getContent()).contains(fileId)
                    && uploaderCanEdit(file.getUserId(), p.getId(), p.getUserId())) {
                return true;
            }
        }
        return false;
    }

    private boolean visibleTo(Long userId, UploadFile file) {
        if (file.getUserId().equals(userId)) {
            return true;
        }
        String like = "%/files/" + file.getId() + "%";
        if (legitimateIn(ownPagesQuery(userId, like), file)) {
            return true;
        }
        List<Long> shared = new ArrayList<>(pageAccess.sharedPageIds(userId));
        for (int i = 0; i < shared.size(); i += IN_BATCH) {
            List<Long> batch = shared.subList(i, Math.min(shared.size(), i + IN_BATCH));
            Query q = entityManager.createNativeQuery(
                            "SELECT p.id, p.user_id, p.content FROM page p WHERE p.id IN (:ids) AND p.content LIKE :pattern")
                    .setParameter("ids", batch)
                    .setParameter("pattern", like);
            if (legitimateIn(q, file)) {
                return true;
            }
        }
        return false;
    }

    private Query ownPagesQuery(Long userId, String like) {
        return entityManager.createNativeQuery(
                        "SELECT p.id, p.user_id, p.content FROM page p WHERE p.user_id = :userId AND p.content LIKE :pattern")
                .setParameter("userId", userId)
                .setParameter("pattern", like);
    }

    /** 결과 행 (id, user_id, content) 중 파일을 정확히 참조하고, 올린 사람이 그 페이지를 편집할 수 있는 행이 있는지 */
    private boolean legitimateIn(Query query, UploadFile file) {
        for (Object row : query.getResultList()) {
            if (!(row instanceof Object[] cols) || cols.length < 3) {
                continue;
            }
            if (!fileRefs(toText(cols[2])).contains(file.getId())) {
                continue;
            }
            Long pageId = ((Number) cols[0]).longValue();
            Long pageOwnerId = ((Number) cols[1]).longValue();
            if (uploaderCanEdit(file.getUserId(), pageId, pageOwnerId)) {
                return true;
            }
        }
        return false;
    }

    private StoredImage toStored(UploadFile file) {
        Path path = storageService.resolve(file.getStoredPath());
        if (!Files.isRegularFile(path)) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return new StoredImage(path, file.getContentType(), file.getOriginalName());
    }

    private static String toText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Object[] arr) {
            return arr.length > 0 ? toText(arr[0]) : "";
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

    private String normalizeContentType(String contentType) {
        if (contentType == null) {
            return "";
        }
        String value = contentType.toLowerCase(Locale.ROOT).trim();
        int semicolon = value.indexOf(';');
        if (semicolon >= 0) {
            value = value.substring(0, semicolon).trim();
        }
        return value;
    }

    public record StoredImage(Path path, String contentType, String originalName) {
    }
}
