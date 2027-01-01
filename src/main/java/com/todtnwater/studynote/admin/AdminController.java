package com.todtnwater.studynote.admin;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.recording.RecordingService;

@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AdminService adminService;
    private final CurrentUser currentUser;
    private final JobStatusService jobStatusService;
    private final RecordingService recordingService;

    public AdminController(AdminService adminService, CurrentUser currentUser, JobStatusService jobStatusService,
                           RecordingService recordingService) {
        this.adminService = adminService;
        this.currentUser = currentUser;
        this.jobStatusService = jobStatusService;
        this.recordingService = recordingService;
    }

    @GetMapping("/chunks/failed")
    public List<JobStatusService.FailedChunkView> failedChunks() {
        return jobStatusService.failedChunks();
    }

    @PostMapping("/chunks/{chunkId}/retry")
    public ResponseEntity<Void> retryChunk(@PathVariable("chunkId") Long chunkId) {
        recordingService.retryFailedChunk(chunkId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/jobs/status")
    public JobStatusService.StatusView jobStatus() {
        return jobStatusService.status();
    }

    @GetMapping("/users")
    public List<AdminUserView> users() {
        return adminService.listUsers(currentUser.id());
    }

    @GetMapping("/pending-count")
    public Map<String, Long> pendingCount() {
        return Map.of("count", adminService.countPending());
    }

    @PatchMapping("/users/{id}")
    public AdminUserView update(@PathVariable("id") Long id, @RequestBody AdminUserUpdateRequest request) {
        if (request == null) {
            return adminService.update(currentUser.id(), id, null, null);
        }
        String status = request.status() == null ? null : request.status().trim().toUpperCase();
        return adminService.update(currentUser.id(), id, status, request.canRecord());
    }

    @PostMapping("/users/{id}/reset-password")
    public Map<String, String> resetPassword(@PathVariable("id") Long id) {
        return Map.of("temporaryPassword", adminService.resetPassword(currentUser.id(), id));
    }

    @DeleteMapping("/users/{id}")
    public ResponseEntity<Void> reject(@PathVariable("id") Long id) {
        adminService.rejectPending(currentUser.id(), id);
        return ResponseEntity.noContent().build();
    }
}
