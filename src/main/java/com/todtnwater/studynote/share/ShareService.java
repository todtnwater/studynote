package com.todtnwater.studynote.share;

import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.page.Page;
import com.todtnwater.studynote.page.PageRepository;
import com.todtnwater.studynote.share.ShareDtos.SharedPage;
import com.todtnwater.studynote.share.ShareDtos.SharedRef;
import com.todtnwater.studynote.share.ShareDtos.SharedSite;
import com.todtnwater.studynote.share.ShareDtos.SharedTreeItem;
import com.todtnwater.studynote.share.ShareDtos.ShareStatus;
import com.todtnwater.studynote.upload.UploadService;
import com.todtnwater.studynote.upload.UploadService.StoredImage;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@Service
public class ShareService {

    public static final String SHARE_NOT_FOUND = "공유가 없거나 중지되었습니다";
    private static final String PAGE_NOT_FOUND = "페이지를 찾을 수 없습니다";
    private static final String DEFAULT_TITLE = "제목 없음";

    // 본문 안의 이미지 주소 /files/{id}. 앞에 단어 문자나 /가 붙은 것(다른 주소의 일부)은 제외
    static final Pattern FILE_REF = Pattern.compile("(?<![\\w/])/files/(\\d+)(?!\\d)");
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{20,64}$");
    private static final int TOKEN_BYTES = 32;

    private final PageShareRepository shareRepository;
    private final PageRepository pageRepository;
    private final UserRepository userRepository;
    private final UploadService uploadService;
    private final SecureRandom random = new SecureRandom();

    public ShareService(PageShareRepository shareRepository, PageRepository pageRepository,
                        UserRepository userRepository, UploadService uploadService) {
        this.shareRepository = shareRepository;
        this.pageRepository = pageRepository;
        this.userRepository = userRepository;
        this.uploadService = uploadService;
    }

    // ---------- 소유자 ----------

    @Transactional(readOnly = true)
    public ShareStatus status(Long userId, Long pageId) {
        requireOwnedPage(userId, pageId);
        return shareRepository.findByPageIdAndUserId(pageId, userId)
                .map(ShareService::toStatus)
                .orElse(new ShareStatus(false, null, true));
    }

    @Transactional
    public ShareStatus enable(Long userId, Long pageId, boolean includeChildren) {
        requireOwnedPage(userId, pageId);
        PageShare share = shareRepository.findByPageIdAndUserId(pageId, userId).orElse(null);
        if (share == null) {
            share = new PageShare(pageId, userId, newToken(), includeChildren);
        } else {
            share.setIncludeChildren(includeChildren);
        }
        try {
            share = shareRepository.saveAndFlush(share);
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "공유 설정이 동시에 바뀌었습니다. 다시 시도하세요");
        }
        return toStatus(share);
    }

    @Transactional
    public void disable(Long userId, Long pageId) {
        requireOwnedPage(userId, pageId);
        shareRepository.findByPageIdAndUserId(pageId, userId).ifPresent(share -> shareRepository.delete(share));
    }

    // ---------- 공개 ----------

    @Transactional(readOnly = true)
    public boolean isValid(String token) {
        try {
            resolve(token);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    @Transactional(readOnly = true)
    public SharedSite site(String token) {
        Resolved r = resolve(token);
        List<SharedTreeItem> items = new ArrayList<>(r.scope.size());
        for (Page p : r.scope.values()) {
            Long parentId = p.getId().equals(r.root.getId()) ? null : p.getParentId();
            items.add(new SharedTreeItem(p.getId(), parentId, titleOf(p), p.getSortOrder()));
        }
        return new SharedSite(titleOf(r.root), r.owner.getDisplayName(), r.share.isIncludeChildren(),
                r.root.getId(), items);
    }

    @Transactional(readOnly = true)
    public SharedPage page(String token, Long pageId) {
        Resolved r = resolve(token);
        Page page = pageId == null ? null : r.scope.get(pageId);
        if (page == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }

        List<SharedRef> breadcrumbs = new ArrayList<>();
        if (!page.getId().equals(r.root.getId())) {
            Set<Long> visited = new HashSet<>();
            visited.add(page.getId());
            Long cursor = page.getParentId();
            while (cursor != null && visited.add(cursor)) {
                Page parent = r.scope.get(cursor);
                if (parent == null) {
                    break;
                }
                breadcrumbs.add(new SharedRef(parent.getId(), titleOf(parent)));
                if (parent.getId().equals(r.root.getId())) {
                    break;
                }
                cursor = parent.getParentId();
            }
            Collections.reverse(breadcrumbs);
        }

        List<SharedRef> children = new ArrayList<>();
        if (r.share.isIncludeChildren()) {
            for (Page p : r.scope.values()) {
                if (page.getId().equals(p.getParentId()) && !p.getId().equals(r.root.getId())) {
                    children.add(new SharedRef(p.getId(), titleOf(p)));
                }
            }
        }

        List<SharedRecording> recordings = shareRepository.findSharedRecordings(r.owner.getId(), page.getId());
        String content = rewriteFileLinks(page.getContent() == null ? "" : page.getContent(), r.share.getToken());
        return new SharedPage(page.getId(), titleOf(page), content, page.getUpdatedAt(),
                breadcrumbs, children, recordings);
    }

    @Transactional(readOnly = true)
    public StoredImage file(String token, Long fileId) {
        Resolved r = resolve(token);
        if (fileId == null || !uploadService.legitimatelyReferenced(fileId, r.scope.values())) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }
        try {
            // 팀원이 붙여 넣은 이미지도 공개 범위 본문에 있으면 보인다 (참조 여부는 위에서 확인)
            return uploadService.loadReferenced(fileId);
        } catch (ApiException e) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }
    }

    // ---------- 내부 ----------

    static String rewriteFileLinks(String content, String token) {
        Matcher m = FILE_REF.matcher(content);
        String prefix = Matcher.quoteReplacement("/s/" + token + "/files/");
        return m.replaceAll(prefix + "$1");
    }

    private Resolved resolve(String token) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }
        PageShare share = shareRepository.findByToken(token)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND));
        User owner = userRepository.findById(share.getUserId()).orElse(null);
        if (owner == null || !User.STATUS_ACTIVE.equals(owner.getStatus())) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }
        List<Page> all = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(owner.getId());
        Page root = null;
        for (Page p : all) {
            if (p.getId().equals(share.getPageId())) {
                root = p;
                break;
            }
        }
        if (root == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, SHARE_NOT_FOUND);
        }
        Map<Long, Page> scope = new LinkedHashMap<>();
        if (share.isIncludeChildren()) {
            collectScope(all, root, scope);
        } else {
            scope.put(root.getId(), root);
        }
        return new Resolved(share, owner, root, scope);
    }

    // 루트부터 깊이 우선(형제는 sortOrder → id 순, 목록이 이미 그 순서)으로 자손을 모은다
    private static void collectScope(List<Page> all, Page root, Map<Long, Page> scope) {
        Map<Long, List<Page>> childrenByParent = new HashMap<>();
        for (Page p : all) {
            if (p.getParentId() != null) {
                childrenByParent.computeIfAbsent(p.getParentId(), k -> new ArrayList<>()).add(p);
            }
        }
        Deque<Page> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Page current = stack.pop();
            if (scope.containsKey(current.getId())) {
                continue;
            }
            scope.put(current.getId(), current);
            List<Page> kids = childrenByParent.get(current.getId());
            if (kids != null) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    stack.push(kids.get(i));
                }
            }
        }
    }

    private void requireOwnedPage(Long userId, Long pageId) {
        if (pageId == null || pageRepository.findByIdAndUserId(pageId, userId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, PAGE_NOT_FOUND);
        }
    }

    private String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ShareStatus toStatus(PageShare share) {
        return new ShareStatus(true, "/s/" + share.getToken(), share.isIncludeChildren());
    }

    private static String titleOf(Page p) {
        String t = p.getTitle();
        return t == null || t.isBlank() ? DEFAULT_TITLE : t;
    }

    private record Resolved(PageShare share, User owner, Page root, Map<Long, Page> scope) {
    }
}
