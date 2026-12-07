package com.todtnwater.studynote.team;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.page.AccessLevel;
import com.todtnwater.studynote.page.Page;
import com.todtnwater.studynote.page.PageAccess;
import com.todtnwater.studynote.page.PageRepository;
import com.todtnwater.studynote.team.TeamDtos.InviteStatus;
import com.todtnwater.studynote.team.TeamDtos.JoinRequestView;
import com.todtnwater.studynote.team.TeamDtos.JoinView;
import com.todtnwater.studynote.team.TeamDtos.MemberView;
import com.todtnwater.studynote.team.TeamDtos.MySharedPage;
import com.todtnwater.studynote.team.TeamDtos.Overview;
import com.todtnwater.studynote.team.TeamDtos.SharedRoot;
import com.todtnwater.studynote.team.TeamDtos.SharedWithMe;
import com.todtnwater.studynote.team.TeamDtos.TeamTreeItem;
import com.todtnwater.studynote.team.TeamDtos.UpdateMemberRequest;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@Service
public class TeamService {

    public static final String INVITE_NOT_FOUND = "초대 링크가 없거나 중지되었습니다";
    public static final int MAX_PENDING_PER_USER = 20;

    private static final String DEFAULT_TITLE = "제목 없음";
    private static final String MEMBER_NOT_FOUND = "팀원을 찾을 수 없습니다";
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{20,64}$");
    private static final int TOKEN_BYTES = 32;

    private final PageInviteRepository inviteRepository;
    private final PageMemberRepository memberRepository;
    private final PageRepository pageRepository;
    private final UserRepository userRepository;
    private final PageAccess pageAccess;
    private final SecureRandom random = new SecureRandom();

    public TeamService(PageInviteRepository inviteRepository, PageMemberRepository memberRepository,
                       PageRepository pageRepository, UserRepository userRepository, PageAccess pageAccess) {
        this.inviteRepository = inviteRepository;
        this.memberRepository = memberRepository;
        this.pageRepository = pageRepository;
        this.userRepository = userRepository;
        this.pageAccess = pageAccess;
    }

    // ---------- 주인: 초대 링크 ----------

    @Transactional(readOnly = true)
    public InviteStatus inviteStatus(Long userId, Long pageId) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        return inviteRepository.findByPageId(pageId).map(TeamService::toInviteStatus)
                .orElse(new InviteStatus(false, null));
    }

    // 없으면 만들고, 있으면 새 토큰으로 바꾼다 (예전 링크는 바로 막힘)
    @Transactional
    public InviteStatus createInvite(Long userId, Long pageId) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        PageInvite invite = inviteRepository.findByPageId(pageId).orElse(null);
        if (invite == null) {
            invite = new PageInvite(pageId, userId, newToken());
        } else {
            invite.setToken(newToken());
            invite.setCreatedAt(LocalDateTime.now());
        }
        try {
            invite = inviteRepository.saveAndFlush(invite);
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "초대 링크가 동시에 바뀌었습니다. 다시 시도하세요");
        }
        return toInviteStatus(invite);
    }

    @Transactional
    public void deleteInvite(Long userId, Long pageId) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        inviteRepository.findByPageId(pageId).ifPresent(invite -> inviteRepository.delete(invite));
    }

    // ---------- 주인: 팀원 ----------

    @Transactional(readOnly = true)
    public List<MemberView> members(Long userId, Long pageId) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        List<PageMember> rows = memberRepository.findByPageIdOrderByCreatedAtAscIdAsc(pageId);
        Map<Long, User> users = loadUsers(rows);
        List<MemberView> result = new ArrayList<>();
        for (PageMember m : rows) {
            User u = users.get(m.getUserId());
            if (u != null) {
                result.add(toMemberView(m, u));
            }
        }
        return result;
    }

    // 승인(status ACTIVE) 또는 역할 변경
    @Transactional
    public MemberView updateMember(Long userId, Long pageId, Long memberUserId, UpdateMemberRequest request) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        if (request == null || (request.role() == null && request.status() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "바꿀 내용이 없습니다");
        }
        PageMember member = memberRepository.findByPageIdAndUserId(pageId, memberUserId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, MEMBER_NOT_FOUND));
        if (request.role() != null) {
            member.setRole(normalizeRole(request.role()));
        }
        if (request.status() != null) {
            String status = request.status().trim().toUpperCase(Locale.ROOT);
            if (!PageMember.STATUS_ACTIVE.equals(status)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "상태는 ACTIVE(승인)만 바꿀 수 있습니다. 거절은 삭제하세요");
            }
            if (!member.isActive()) {
                member.setStatus(PageMember.STATUS_ACTIVE);
                member.setDecidedAt(LocalDateTime.now());
            }
        }
        memberRepository.save(member);
        User u = userRepository.findById(memberUserId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, MEMBER_NOT_FOUND));
        return toMemberView(member, u);
    }

    // 요청 거절 또는 팀원 내보내기
    @Transactional
    public void removeMember(Long userId, Long pageId, Long memberUserId) {
        pageAccess.require(userId, pageId, AccessLevel.OWNER);
        PageMember member = memberRepository.findByPageIdAndUserId(pageId, memberUserId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, MEMBER_NOT_FOUND));
        memberRepository.delete(member);
    }

    // 팀원 본인: 공유받은 페이지에서 나가기 / 보낸 요청 취소
    @Transactional
    public void leave(Long userId, Long pageId) {
        PageMember member = pageId == null ? null : memberRepository.findByPageIdAndUserId(pageId, userId).orElse(null);
        if (member == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "참여 중인 페이지가 아닙니다");
        }
        memberRepository.delete(member);
    }

    // ---------- 목록 ----------

    // 내 모든 페이지에 들어온 참여 요청
    @Transactional(readOnly = true)
    public List<JoinRequestView> requests(Long ownerId) {
        List<PageMember> pending = new ArrayList<>();
        for (PageMember m : memberRepository.findForOwner(ownerId)) {
            if (PageMember.STATUS_PENDING.equals(m.getStatus())) {
                pending.add(m);
            }
        }
        if (pending.isEmpty()) {
            return List.of();
        }
        Map<Long, User> users = loadUsers(pending);
        Map<Long, Page> pages = loadPages(pending);
        List<JoinRequestView> result = new ArrayList<>();
        for (PageMember m : pending) {
            User u = users.get(m.getUserId());
            Page p = pages.get(m.getPageId());
            if (u == null || p == null || !User.STATUS_ACTIVE.equals(u.getStatus())) {
                continue;
            }
            result.add(new JoinRequestView(p.getId(), titleOf(p), u.getId(), u.getUsername(), u.getDisplayName(),
                    m.getCreatedAt()));
        }
        return result;
    }

    // 사이드바 "공유받은 페이지"
    @Transactional(readOnly = true)
    public List<SharedRoot> tree(Long userId) {
        List<SharedRoot> result = new ArrayList<>();
        for (PageAccess.SharedScope scope : pageAccess.sharedScopes(userId)) {
            List<TeamTreeItem> items = new ArrayList<>(scope.pages().size());
            for (Page p : scope.pages()) {
                Long parentId = p.getId().equals(scope.root().getId()) ? null : p.getParentId();
                items.add(new TeamTreeItem(p.getId(), parentId, titleOf(p), p.getSortOrder()));
            }
            result.add(new SharedRoot(scope.root().getId(), titleOf(scope.root()), scope.owner().getDisplayName(),
                    scope.level().name(), items));
        }
        return result;
    }

    // #/team 화면 한 번에
    @Transactional(readOnly = true)
    public Overview overview(Long userId) {
        List<JoinRequestView> requests = requests(userId);

        // 내가 공유한 페이지: 초대 링크가 있거나 팀원(요청 포함)이 있는 내 페이지
        Map<Long, PageInvite> invites = new HashMap<>();
        for (PageInvite invite : inviteRepository.findByOwnerId(userId)) {
            invites.put(invite.getPageId(), invite);
        }
        List<PageMember> memberRows = memberRepository.findForOwner(userId);
        Map<Long, User> memberUsers = loadUsers(memberRows);
        Map<Long, List<MemberView>> membersByPage = new HashMap<>();
        for (PageMember m : memberRows) {
            User u = memberUsers.get(m.getUserId());
            if (u != null) {
                membersByPage.computeIfAbsent(m.getPageId(), k -> new ArrayList<>()).add(toMemberView(m, u));
            }
        }
        List<MySharedPage> myShared = new ArrayList<>();
        for (Page p : pageRepository.findByUserIdOrderBySortOrderAscIdAsc(userId)) {
            PageInvite invite = invites.get(p.getId());
            List<MemberView> members = membersByPage.get(p.getId());
            if (invite == null && members == null) {
                continue;
            }
            myShared.add(new MySharedPage(p.getId(), titleOf(p),
                    invite == null ? new InviteStatus(false, null) : toInviteStatus(invite),
                    members == null ? List.of() : members));
        }

        // 공유받은 페이지 (승인된 것 + 보낸 요청)
        List<PageMember> mine = memberRepository.findByUserIdOrderByCreatedAtAsc(userId);
        Map<Long, Page> minePages = loadPages(mine);
        Set<Long> ownerIds = new HashSet<>();
        for (Page p : minePages.values()) {
            ownerIds.add(p.getUserId());
        }
        Map<Long, User> owners = new HashMap<>();
        for (User u : userRepository.findAllById(ownerIds)) {
            owners.put(u.getId(), u);
        }
        List<SharedWithMe> sharedWithMe = new ArrayList<>();
        for (PageMember m : mine) {
            Page p = minePages.get(m.getPageId());
            if (p == null) {
                continue;
            }
            User owner = owners.get(p.getUserId());
            if (owner == null || !User.STATUS_ACTIVE.equals(owner.getStatus()) || owner.getId().equals(userId)) {
                continue;
            }
            sharedWithMe.add(new SharedWithMe(p.getId(), titleOf(p), owner.getDisplayName(), m.getRole(),
                    m.getStatus(), m.getCreatedAt()));
        }
        return new Overview(requests, myShared, sharedWithMe);
    }

    // ---------- 초대 링크로 참여 요청 ----------

    /** 토큰이 잘못됐거나 주인이 정지됐으면 null */
    @Transactional(readOnly = true)
    public JoinView joinInfo(String token, Long userId) {
        Target t = findTarget(token);
        if (t == null) {
            return null;
        }
        return new JoinView(t.page.getId(), titleOf(t.page), t.owner.getDisplayName(), stateOf(t, userId));
    }

    @Transactional
    public JoinView requestJoin(String token, Long userId) {
        Target t = findTarget(token);
        if (t == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, INVITE_NOT_FOUND);
        }
        String state = stateOf(t, userId);
        if (!"NONE".equals(state)) {
            return new JoinView(t.page.getId(), titleOf(t.page), t.owner.getDisplayName(), state);
        }
        if (memberRepository.countByUserIdAndStatus(userId, PageMember.STATUS_PENDING) >= MAX_PENDING_PER_USER) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                    "승인 대기 중인 요청이 너무 많습니다 (최대 " + MAX_PENDING_PER_USER + "개). 기존 요청이 처리된 뒤 다시 시도하세요");
        }
        try {
            memberRepository.saveAndFlush(new PageMember(t.page.getId(), userId, PageMember.ROLE_VIEW,
                    PageMember.STATUS_PENDING));
        } catch (DataIntegrityViolationException e) {
            // 두 번 누름 등 동시 요청: 이미 들어간 행이 있다. 이 트랜잭션은 롤백 전용이 되었으므로
            // 정상 반환하면 커밋 때 UnexpectedRollbackException(500)이 난다 → 예외로 끝낸다
            throw new ApiException(HttpStatus.CONFLICT, "이미 참여 요청을 보냈습니다");
        }
        return new JoinView(t.page.getId(), titleOf(t.page), t.owner.getDisplayName(), "PENDING");
    }

    // ---------- 내부 ----------

    private record Target(PageInvite invite, Page page, User owner) {
    }

    private Target findTarget(String token) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            return null;
        }
        PageInvite invite = inviteRepository.findByToken(token).orElse(null);
        if (invite == null) {
            return null;
        }
        Page page = pageRepository.findById(invite.getPageId()).orElse(null);
        if (page == null || !page.getUserId().equals(invite.getOwnerId())) {
            return null;
        }
        User owner = userRepository.findById(page.getUserId()).orElse(null);
        if (owner == null || !User.STATUS_ACTIVE.equals(owner.getStatus())) {
            return null;
        }
        return new Target(invite, page, owner);
    }

    private String stateOf(Target t, Long userId) {
        if (t.page.getUserId().equals(userId)) {
            return "OWN";
        }
        PageMember existing = memberRepository.findByPageIdAndUserId(t.page.getId(), userId).orElse(null);
        if (existing != null) {
            return existing.isActive() ? "ACTIVE" : "PENDING";
        }
        // 위 페이지로 이미 팀원이면 바로 열 수 있다
        if (pageAccess.level(userId, t.page.getId()).atLeast(AccessLevel.VIEW)) {
            return "ACTIVE";
        }
        return "NONE";
    }

    private Map<Long, User> loadUsers(List<PageMember> rows) {
        Set<Long> ids = new HashSet<>();
        for (PageMember m : rows) {
            ids.add(m.getUserId());
        }
        Map<Long, User> map = new HashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        for (User u : userRepository.findAllById(ids)) {
            map.put(u.getId(), u);
        }
        return map;
    }

    private Map<Long, Page> loadPages(List<PageMember> rows) {
        Set<Long> ids = new HashSet<>();
        for (PageMember m : rows) {
            ids.add(m.getPageId());
        }
        Map<Long, Page> map = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        for (Page p : pageRepository.findAllById(ids)) {
            map.put(p.getId(), p);
        }
        return map;
    }

    private static String normalizeRole(String role) {
        String value = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        if (!PageMember.ROLE_EDIT.equals(value) && !PageMember.ROLE_VIEW.equals(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "역할은 EDIT 또는 VIEW만 가능합니다");
        }
        return value;
    }

    private static MemberView toMemberView(PageMember m, User u) {
        return new MemberView(u.getId(), u.getUsername(), u.getDisplayName(), m.getRole(), m.getStatus(),
                m.getCreatedAt());
    }

    private static InviteStatus toInviteStatus(PageInvite invite) {
        return new InviteStatus(true, "/join/" + invite.getToken());
    }

    private String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String titleOf(Page p) {
        String t = p.getTitle();
        return t == null || t.isBlank() ? DEFAULT_TITLE : t;
    }
}
