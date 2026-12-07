package com.todtnwater.studynote.team;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.page.AccessLevel;
import com.todtnwater.studynote.page.PageAccess;
import com.todtnwater.studynote.recording.Recording;
import com.todtnwater.studynote.recording.RecordingDetail;
import com.todtnwater.studynote.recording.RecordingRepository;
import com.todtnwater.studynote.recording.RecordingService;
import com.todtnwater.studynote.recording.RecordingSummary;
import com.todtnwater.studynote.team.TeamDtos.InviteStatus;
import com.todtnwater.studynote.team.TeamDtos.JoinRequestView;
import com.todtnwater.studynote.team.TeamDtos.MemberView;
import com.todtnwater.studynote.team.TeamDtos.Overview;
import com.todtnwater.studynote.team.TeamDtos.SharedRoot;
import com.todtnwater.studynote.team.TeamDtos.UpdateMemberRequest;

// 팀 공유 API. 초대·팀원 관리는 페이지 주인만, 목록·녹음 읽기는 주인과 팀원.
@RestController
public class TeamController {

    private static final String RECORDING_NOT_FOUND = "녹음을 찾을 수 없습니다";

    private final TeamService teamService;
    private final PageAccess pageAccess;
    private final RecordingRepository recordingRepository;
    private final RecordingService recordingService;
    private final CurrentUser currentUser;

    public TeamController(TeamService teamService, PageAccess pageAccess, RecordingRepository recordingRepository,
                          RecordingService recordingService, CurrentUser currentUser) {
        this.teamService = teamService;
        this.pageAccess = pageAccess;
        this.recordingRepository = recordingRepository;
        this.recordingService = recordingService;
        this.currentUser = currentUser;
    }

    // ---------- 초대 링크 (주인) ----------

    @GetMapping("/api/pages/{id}/invite")
    public InviteStatus invite(@PathVariable("id") Long id) {
        return teamService.inviteStatus(currentUser.id(), id);
    }

    @PostMapping("/api/pages/{id}/invite")
    public InviteStatus createInvite(@PathVariable("id") Long id) {
        return teamService.createInvite(currentUser.id(), id);
    }

    @DeleteMapping("/api/pages/{id}/invite")
    public ResponseEntity<Void> deleteInvite(@PathVariable("id") Long id) {
        teamService.deleteInvite(currentUser.id(), id);
        return ResponseEntity.noContent().build();
    }

    // ---------- 팀원 (주인) ----------

    @GetMapping("/api/pages/{id}/members")
    public List<MemberView> members(@PathVariable("id") Long id) {
        return teamService.members(currentUser.id(), id);
    }

    @PatchMapping("/api/pages/{id}/members/{userId}")
    public MemberView updateMember(@PathVariable("id") Long id, @PathVariable("userId") Long userId,
                                   @RequestBody(required = false) UpdateMemberRequest request) {
        return teamService.updateMember(currentUser.id(), id, userId, request);
    }

    @DeleteMapping("/api/pages/{id}/members/{userId}")
    public ResponseEntity<Void> removeMember(@PathVariable("id") Long id, @PathVariable("userId") Long userId) {
        teamService.removeMember(currentUser.id(), id, userId);
        return ResponseEntity.noContent().build();
    }

    // ---------- 목록 ----------

    @GetMapping("/api/team/requests")
    public List<JoinRequestView> requests() {
        return teamService.requests(currentUser.id());
    }

    @GetMapping("/api/team/tree")
    public List<SharedRoot> tree() {
        return teamService.tree(currentUser.id());
    }

    @GetMapping("/api/team/overview")
    public Overview overview() {
        return teamService.overview(currentUser.id());
    }

    // 팀원 본인이 나가기 / 보낸 요청 취소
    @DeleteMapping("/api/team/memberships/{pageId}")
    public ResponseEntity<Void> leave(@PathVariable("pageId") Long pageId) {
        teamService.leave(currentUser.id(), pageId);
        return ResponseEntity.noContent().build();
    }

    // ---------- 공유 페이지의 녹음 (읽기 전용) ----------
    // /api/recordings/** 는 관리자 전용 그대로 두고, 페이지 접근 권한으로 읽기만 연다.

    @GetMapping("/api/team/pages/{pageId}/recordings")
    public List<RecordingSummary> pageRecordings(@PathVariable("pageId") Long pageId) {
        PageAccess.Resolved r = pageAccess.require(currentUser.id(), pageId, AccessLevel.VIEW);
        return recordingService.list(r.page().getUserId(), pageId);
    }

    @GetMapping("/api/team/recordings/{id}")
    public RecordingDetail recording(@PathVariable("id") Long id) {
        Recording recording = recordingRepository.findById(id).orElse(null);
        if (recording == null || recording.getPageId() == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, RECORDING_NOT_FOUND);
        }
        PageAccess.Resolved r = pageAccess.resolve(currentUser.id(), recording.getPageId());
        if (r.level() == AccessLevel.NONE || !r.page().getUserId().equals(recording.getUserId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, RECORDING_NOT_FOUND);
        }
        return recordingService.getDetail(recording.getUserId(), id);
    }
}
