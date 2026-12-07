package com.todtnwater.studynote.page;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.team.PageMember;
import com.todtnwater.studynote.team.PageMemberRepository;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

/**
 * 페이지 접근 규칙 (한 곳에서만 판단한다).
 * - 주인(page.user_id)이면 OWNER
 * - 아니면 그 페이지와 모든 조상 중 내가 승인된(ACTIVE) 팀원인 페이지의 역할 중 가장 강한 것 (EDIT > VIEW)
 * - 주인 계정이 정지·대기 상태면 팀원 접근도 막는다 (공개 링크와 같은 규칙)
 */
@Component
public class PageAccess {

    public static final String NOT_FOUND = "페이지를 찾을 수 없습니다";

    private final PageRepository pageRepository;
    private final PageMemberRepository memberRepository;
    private final UserRepository userRepository;

    public PageAccess(PageRepository pageRepository, PageMemberRepository memberRepository,
                      UserRepository userRepository) {
        this.pageRepository = pageRepository;
        this.memberRepository = memberRepository;
        this.userRepository = userRepository;
    }

    /**
     * 판단 결과. level이 NONE이면 page 외 나머지는 비어 있을 수 있다.
     * sharedRootId: 팀원일 때 볼 수 있는 가장 위 페이지 (브레드크럼을 여기서 끊는다). 주인이면 null.
     */
    public record Resolved(Page page, AccessLevel level, Long sharedRootId, User owner,
                           List<Page> ownerPages, Map<Long, Page> byId) {
    }

    /** 공유받은 묶음 하나: 가장 위 팀원 페이지(root)와 그 아래 전부 (root부터 깊이 우선, 형제는 sortOrder → id 순) */
    public record SharedScope(User owner, Page root, AccessLevel level, List<Page> pages) {
    }

    @Transactional(readOnly = true)
    public Resolved resolve(Long userId, Long pageId) {
        if (userId == null || pageId == null) {
            return none(null);
        }
        Page page = pageRepository.findById(pageId).orElse(null);
        if (page == null) {
            return none(null);
        }
        if (page.getUserId().equals(userId)) {
            List<Page> all = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(userId);
            User owner = userRepository.findById(userId).orElse(null);
            return new Resolved(page, AccessLevel.OWNER, null, owner, all, indexById(all));
        }
        List<PageMember> memberships = memberRepository.findByUserIdAndStatus(userId, PageMember.STATUS_ACTIVE);
        if (memberships.isEmpty()) {
            return none(page);
        }
        Map<Long, String> roleByPage = new HashMap<>();
        for (PageMember m : memberships) {
            roleByPage.put(m.getPageId(), m.getRole());
        }
        User owner = userRepository.findById(page.getUserId()).orElse(null);
        if (owner == null || !User.STATUS_ACTIVE.equals(owner.getStatus())) {
            return none(page);
        }
        List<Page> all = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(owner.getId());
        Map<Long, Page> byId = indexById(all);
        AccessLevel level = AccessLevel.NONE;
        Long sharedRoot = null;
        Set<Long> visited = new HashSet<>();
        Long cursor = page.getId();
        while (cursor != null && visited.add(cursor)) {
            Page current = byId.get(cursor);
            if (current == null) {
                break;
            }
            String role = roleByPage.get(cursor);
            if (role != null) {
                AccessLevel granted = AccessLevel.ofRole(role);
                if (granted != AccessLevel.NONE) {
                    level = AccessLevel.max(level, granted);
                    sharedRoot = cursor;
                }
            }
            cursor = current.getParentId();
        }
        if (level == AccessLevel.NONE) {
            return none(page);
        }
        return new Resolved(page, level, sharedRoot, owner, all, byId);
    }

    /**
     * 최소 수준을 요구한다. 접근 불가(NONE)는 404, 볼 수는 있지만 수준이 모자라면 403.
     */
    @Transactional(readOnly = true)
    public Resolved require(Long userId, Long pageId, AccessLevel min) {
        Resolved r = resolve(userId, pageId);
        if (r.level() == AccessLevel.NONE) {
            throw new ApiException(HttpStatus.NOT_FOUND, NOT_FOUND);
        }
        if (!r.level().atLeast(min)) {
            String message = min == AccessLevel.OWNER
                    ? "페이지 주인만 할 수 있습니다"
                    : "이 페이지를 수정할 권한이 없습니다";
            throw new ApiException(HttpStatus.FORBIDDEN, message);
        }
        return r;
    }

    @Transactional(readOnly = true)
    public AccessLevel level(Long userId, Long pageId) {
        return resolve(userId, pageId).level();
    }

    /** 팀원으로 볼 수 있는 남의 페이지 id 전부 (내 페이지는 포함하지 않음) */
    @Transactional(readOnly = true)
    public Set<Long> sharedPageIds(Long userId) {
        Set<Long> ids = new HashSet<>();
        for (SharedScope scope : sharedScopes(userId)) {
            for (Page p : scope.pages()) {
                ids.add(p.getId());
            }
        }
        return ids;
    }

    @Transactional(readOnly = true)
    public List<SharedScope> sharedScopes(Long userId) {
        List<PageMember> memberships = memberRepository.findByUserIdAndStatus(userId, PageMember.STATUS_ACTIVE);
        if (memberships.isEmpty()) {
            return List.of();
        }
        Map<Long, String> roleByPage = new HashMap<>();
        for (PageMember m : memberships) {
            roleByPage.put(m.getPageId(), m.getRole());
        }
        // 팀원 페이지를 주인별로 묶는다
        Map<Long, List<Long>> memberPagesByOwner = new LinkedHashMap<>();
        for (Page p : pageRepository.findAllById(roleByPage.keySet())) {
            if (p.getUserId().equals(userId)) {
                continue;
            }
            memberPagesByOwner.computeIfAbsent(p.getUserId(), k -> new ArrayList<>()).add(p.getId());
        }
        List<SharedScope> scopes = new ArrayList<>();
        for (Map.Entry<Long, List<Long>> entry : memberPagesByOwner.entrySet()) {
            User owner = userRepository.findById(entry.getKey()).orElse(null);
            if (owner == null || !User.STATUS_ACTIVE.equals(owner.getStatus())) {
                continue;
            }
            List<Page> all = pageRepository.findByUserIdOrderBySortOrderAscIdAsc(owner.getId());
            Map<Long, Page> byId = indexById(all);
            Set<Long> memberPageIds = new HashSet<>(entry.getValue());
            Map<Long, List<Page>> childrenByParent = childrenByParent(all);
            for (Long memberPageId : entry.getValue()) {
                Page root = byId.get(memberPageId);
                if (root == null || hasMemberAncestor(root, byId, memberPageIds)) {
                    continue;
                }
                AccessLevel level = AccessLevel.ofRole(roleByPage.get(memberPageId));
                if (level == AccessLevel.NONE) {
                    continue;
                }
                scopes.add(new SharedScope(owner, root, level, collectSubtree(root, childrenByParent)));
            }
        }
        scopes.sort(Comparator
                .comparing((SharedScope s) -> s.owner().getDisplayName() == null ? "" : s.owner().getDisplayName())
                .thenComparing(s -> s.root().getTitle() == null ? "" : s.root().getTitle())
                .thenComparing(s -> s.root().getId()));
        return scopes;
    }

    private static boolean hasMemberAncestor(Page page, Map<Long, Page> byId, Set<Long> memberPageIds) {
        Set<Long> visited = new HashSet<>();
        visited.add(page.getId());
        Long cursor = page.getParentId();
        while (cursor != null && visited.add(cursor)) {
            if (memberPageIds.contains(cursor)) {
                return true;
            }
            Page parent = byId.get(cursor);
            if (parent == null) {
                return false;
            }
            cursor = parent.getParentId();
        }
        return false;
    }

    public static Map<Long, List<Page>> childrenByParent(List<Page> all) {
        Map<Long, List<Page>> result = new HashMap<>();
        for (Page p : all) {
            if (p.getParentId() != null) {
                result.computeIfAbsent(p.getParentId(), k -> new ArrayList<>()).add(p);
            }
        }
        return result;
    }

    // all이 이미 sortOrder → id 순이므로 형제 순서가 유지된다
    public static List<Page> collectSubtree(Page root, Map<Long, List<Page>> childrenByParent) {
        List<Page> out = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        Deque<Page> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Page current = stack.pop();
            if (!seen.add(current.getId())) {
                continue;
            }
            out.add(current);
            List<Page> kids = childrenByParent.get(current.getId());
            if (kids != null) {
                for (int i = kids.size() - 1; i >= 0; i--) {
                    stack.push(kids.get(i));
                }
            }
        }
        return out;
    }

    private static Map<Long, Page> indexById(List<Page> pages) {
        Map<Long, Page> map = new HashMap<>();
        for (Page p : pages) {
            map.put(p.getId(), p);
        }
        return map;
    }

    private static Resolved none(Page page) {
        return new Resolved(page, AccessLevel.NONE, null, null, Collections.emptyList(), Collections.emptyMap());
    }
}
