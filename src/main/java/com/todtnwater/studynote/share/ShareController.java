package com.todtnwater.studynote.share;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.share.ShareDtos.ShareRequest;
import com.todtnwater.studynote.share.ShareDtos.ShareStatus;

// 페이지 주인이 공유 링크를 켜고 끄는 API
@RestController
@RequestMapping("/api/pages/{id}/share")
public class ShareController {

    private final ShareService shareService;
    private final CurrentUser currentUser;

    public ShareController(ShareService shareService, CurrentUser currentUser) {
        this.shareService = shareService;
        this.currentUser = currentUser;
    }

    @GetMapping
    public ShareStatus status(@PathVariable("id") Long id) {
        return shareService.status(currentUser.id(), id);
    }

    @PostMapping
    public ShareStatus enable(@PathVariable("id") Long id, @RequestBody(required = false) ShareRequest request) {
        boolean includeChildren = request == null || request.includeChildren() == null || request.includeChildren();
        return shareService.enable(currentUser.id(), id, includeChildren);
    }

    @DeleteMapping
    public ResponseEntity<Void> disable(@PathVariable("id") Long id) {
        shareService.disable(currentUser.id(), id);
        return ResponseEntity.noContent().build();
    }
}
