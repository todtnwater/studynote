package com.todtnwater.studynote.team;

import java.time.LocalDateTime;
import java.util.List;

public final class TeamDtos {

    private TeamDtos() {
    }

    public record InviteStatus(boolean enabled, String url) {
    }

    public record MemberView(Long userId, String username, String displayName, String role, String status,
                             LocalDateTime createdAt) {
    }

    public record UpdateMemberRequest(String role, String status) {
    }

    public record JoinRequestView(Long pageId, String pageTitle, Long userId, String username, String displayName,
                                  LocalDateTime createdAt) {
    }

    public record TeamTreeItem(Long id, Long parentId, String title, int sortOrder) {
    }

    public record SharedRoot(Long rootId, String title, String ownerName, String role, List<TeamTreeItem> pages) {
    }

    public record MySharedPage(Long pageId, String title, InviteStatus invite, List<MemberView> members) {
    }

    public record SharedWithMe(Long pageId, String title, String ownerName, String role, String status,
                               LocalDateTime createdAt) {
    }

    public record Overview(List<JoinRequestView> requests, List<MySharedPage> myShared,
                           List<SharedWithMe> sharedWithMe) {
    }

    // 초대 링크 화면용. state: OWN(내 페이지) | ACTIVE(이미 팀원) | PENDING(요청 보냄) | NONE
    public record JoinView(Long pageId, String title, String ownerName, String state) {
    }
}
