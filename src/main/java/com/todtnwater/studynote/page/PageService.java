package com.todtnwater.studynote.page;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.page.PageDtos.CreatePageRequest;
import com.todtnwater.studynote.page.PageDtos.MovePageRequest;
import com.todtnwater.studynote.page.PageDtos.PageDetail;
import com.todtnwater.studynote.page.PageDtos.PageRef;
import com.todtnwater.studynote.page.PageDtos.PageTreeItem;
import com.todtnwater.studynote.page.PageDtos.UpdatePageRequest;
import com.todtnwater.studynote.share.PageShareRepository;
import com.todtnwater.studynote.team.PageInviteRepository;
import com.todtnwater.studynote.team.PageMemberRepository;
import com.todtnwater.studynote.upload.UploadService;

@Service
public class PageService {

    private static final String DEFAULT_TITLE = "제목 없음";
    private static final String NOT_FOUND = "페이지를 찾을 수 없습니다";

    private final PageRepository pageRepository;
    private final PageShareRepository pageShareRepository;
    private final PageMemberRepository pageMemberRepository;
    private final PageInviteRepository pageInviteRepository;
    private final PageAccess pageAccess;
    private final UploadService uploadService;

    public PageService(PageRepository pageRepository, PageShareRepository pageShareRepository,
                       PageMemberRepository pageMemberRepository, PageInviteRepository pageInviteRepository,
                       PageAccess pageAccess, UploadService uploadService) {
        this.pageRepository = pageRepository;
        this.pageShareRepository = pageShareRepository;
        this.pageMemberRepository = pageMemberRepository;
        this.pageInviteRepository = pageInviteRepository;
        this.pageAccess = pageAccess;
        this.uploadService = uploadService;
    }

    // 사이드바 "페이지": 내 페이지만 (공유받은 페이지는 /api/team/tree)
    @Transactional(readOnly = true)
    public List<PageTreeItem> tree(Long userId) {
        List<Page> pages = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(userId);
        List<PageTreeItem> result = new ArrayList<>(pages.size());
        for (Page p : pages) {
            result.add(new PageTreeItem(p.getId(), p.getParentId(), p.getTitle(), p.getSortOrder()));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public PageDetail get(Long userId, Long pageId) {
        PageAccess.Resolved r = pageAccess.require(userId, pageId, AccessLevel.VIEW);
        return buildDetail(r.page(), r);
    }

    @Transactional
    public PageDetail create(Long userId, CreatePageRequest request) {
        Long parentId = request.parentId();
        Long ownerId = userId;
        List<Page> siblingsSource;
        if (parentId != null) {
            // 주인 또는 편집 팀원. 새 페이지는 주인의 트리(user_id = 주인)에 들어가고 만든 사람은 created_by
            PageAccess.Resolved parent = pageAccess.require(userId, parentId, AccessLevel.EDIT);
            ownerId = parent.page().getUserId();
            siblingsSource = parent.ownerPages();
        } else {
            siblingsSource = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(userId);
        }
        String title = request.title() == null ? "" : request.title().trim();
        if (title.isEmpty()) {
            title = DEFAULT_TITLE;
        }
        if (title.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "제목은 200자 이하여야 합니다");
        }
        int maxOrder = -1;
        for (Page p : siblingsSource) {
            if (Objects.equals(p.getParentId(), parentId) && p.getSortOrder() > maxOrder) {
                maxOrder = p.getSortOrder();
            }
        }
        Page page = new Page(ownerId, parentId, title, maxOrder + 1);
        page.setCreatedBy(userId);
        page = pageRepository.save(page);
        return get(userId, page.getId());
    }

    /**
     * 주인 또는 편집 팀원. version이 오면 읽은 뒤 다른 저장이 있었는지 확인하고, 있었으면 PageConflictException.
     * 새로 들어간 이미지 주소(/files/{id})는 저장하는 사람이 볼 수 있는 파일이어야 한다
     * (남의 비공개 이미지 번호를 적어 넣어 보는 것을 막는다).
     */
    @Transactional
    public PageDetail update(Long userId, Long pageId, UpdatePageRequest request) {
        PageAccess.Resolved r = pageAccess.require(userId, pageId, AccessLevel.EDIT);
        String title = request.title() == null ? "" : request.title().trim();
        if (title.isEmpty() || title.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "제목은 1~200자여야 합니다");
        }
        String content = request.content() == null ? "" : request.content();
        if (content.length() > 2_000_000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "본문은 2,000,000자 이하여야 합니다");
        }
        Integer version = request.version();
        if (version != null && version != r.page().getVersion()) {
            throw new PageConflictException();
        }
        Set<Long> added = UploadService.fileRefs(content);
        added.removeAll(UploadService.fileRefs(r.page().getContent()));
        for (Long fileId : added) {
            if (!uploadService.canReference(fileId, pageId, r.page().getUserId())) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "볼 수 없는 이미지(/files/" + fileId + ")가 들어 있어 저장할 수 없습니다");
            }
        }
        LocalDateTime now = LocalDateTime.now();
        int changed = version != null
                ? pageRepository.updateIfVersion(pageId, title, content, now, version)
                : pageRepository.updateUnchecked(pageId, title, content, now);
        if (changed == 0) {
            if (version != null) {
                throw new PageConflictException();
            }
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        return get(userId, pageId);
    }

    @Transactional
    public PageDetail move(Long userId, Long pageId, MovePageRequest request) {
        PageAccess.Resolved r = pageAccess.require(userId, pageId, AccessLevel.OWNER);
        List<Page> all = r.ownerPages();
        Map<Long, Page> byId = r.byId();
        Page page = byId.get(pageId);
        if (page == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        Long newParentId = request.parentId();
        if (newParentId != null) {
            if (!byId.containsKey(newParentId)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "옮길 위치의 페이지를 찾을 수 없습니다");
            }
            Set<Long> forbidden = collectSubtreeIds(all, pageId);
            if (forbidden.contains(newParentId)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "자기 자신이나 하위 페이지 밑으로는 옮길 수 없습니다");
            }
        }
        Long oldParentId = page.getParentId();

        List<Page> destSiblings = new ArrayList<>();
        for (Page p : all) {
            if (!p.getId().equals(pageId) && Objects.equals(p.getParentId(), newParentId)) {
                destSiblings.add(p);
            }
        }
        int index = request.sortOrder();
        if (index < 0) {
            index = 0;
        }
        if (index > destSiblings.size()) {
            index = destSiblings.size();
        }
        destSiblings.add(index, page);
        page.setParentId(newParentId);
        for (int i = 0; i < destSiblings.size(); i++) {
            Page sibling = destSiblings.get(i);
            if (sibling.getSortOrder() != i || sibling == page) {
                sibling.setSortOrder(i);
            }
        }

        if (!Objects.equals(oldParentId, newParentId)) {
            List<Page> sourceSiblings = new ArrayList<>();
            for (Page p : all) {
                if (!p.getId().equals(pageId) && Objects.equals(p.getParentId(), oldParentId)) {
                    sourceSiblings.add(p);
                }
            }
            for (int i = 0; i < sourceSiblings.size(); i++) {
                Page sibling = sourceSiblings.get(i);
                if (sibling.getSortOrder() != i) {
                    sibling.setSortOrder(i);
                }
            }
        }

        pageRepository.saveAll(all);
        return buildDetail(page, r);
    }

    @Transactional
    public void delete(Long userId, Long pageId) {
        PageAccess.Resolved r = pageAccess.require(userId, pageId, AccessLevel.OWNER);
        Set<Long> ids = collectSubtreeIds(r.ownerPages(), pageId);
        List<Long> idList = new ArrayList<>(ids);
        pageRepository.detachRecordings(userId, idList);
        pageShareRepository.deleteByUserIdAndPageIds(userId, idList);
        pageMemberRepository.deleteByPageIds(idList);
        pageInviteRepository.deleteByPageIds(idList);
        pageRepository.deleteAllByIdInBatch(idList);
    }

    private PageDetail buildDetail(Page page, PageAccess.Resolved r) {
        Map<Long, Page> byId = r.byId();
        boolean owner = r.level() == AccessLevel.OWNER;
        List<PageRef> breadcrumbs = new ArrayList<>();
        // 팀원에게는 공유받은 맨 위 페이지까지만 보여 준다 (그 위 주인의 페이지 제목은 숨김)
        boolean atSharedRoot = !owner && page.getId().equals(r.sharedRootId());
        if (!atSharedRoot) {
            Set<Long> visited = new HashSet<>();
            visited.add(page.getId());
            Long cursor = page.getParentId();
            while (cursor != null && visited.add(cursor)) {
                Page parent = byId.get(cursor);
                if (parent == null) {
                    break;
                }
                breadcrumbs.add(new PageRef(parent.getId(), parent.getTitle()));
                if (!owner && parent.getId().equals(r.sharedRootId())) {
                    break;
                }
                cursor = parent.getParentId();
            }
            Collections.reverse(breadcrumbs);
        }

        List<Page> childPages = new ArrayList<>();
        for (Page p : r.ownerPages()) {
            if (page.getId().equals(p.getParentId())) {
                childPages.add(p);
            }
        }
        childPages.sort((a, b) -> {
            int c = Integer.compare(a.getSortOrder(), b.getSortOrder());
            return c != 0 ? c : Long.compare(a.getId(), b.getId());
        });
        List<PageRef> children = new ArrayList<>(childPages.size());
        for (Page c : childPages) {
            children.add(new PageRef(c.getId(), c.getTitle()));
        }

        String ownerName = r.owner() == null ? null : r.owner().getDisplayName();
        return new PageDetail(
                page.getId(),
                page.getParentId(),
                page.getTitle(),
                page.getContent(),
                page.getCreatedAt(),
                page.getUpdatedAt(),
                breadcrumbs,
                children,
                r.level().name(),
                page.getVersion(),
                ownerName);
    }

    private Set<Long> collectSubtreeIds(List<Page> all, Long rootId) {
        Set<Long> result = new HashSet<>();
        Map<Long, List<Page>> childrenByParent = PageAccess.childrenByParent(all);
        ArrayDeque<Long> stack = new ArrayDeque<>();
        stack.push(rootId);
        while (!stack.isEmpty()) {
            Long current = stack.pop();
            if (!result.add(current)) {
                continue;
            }
            List<Page> kids = childrenByParent.get(current);
            if (kids != null) {
                for (Page kid : kids) {
                    stack.push(kid.getId());
                }
            }
        }
        return result;
    }
}
