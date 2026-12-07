package com.todtnwater.studynote.page;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.page.PageDtos.CreatePageRequest;
import com.todtnwater.studynote.page.PageDtos.MovePageRequest;
import com.todtnwater.studynote.page.PageDtos.PageDetail;
import com.todtnwater.studynote.page.PageDtos.PageTreeItem;
import com.todtnwater.studynote.page.PageDtos.UpdatePageRequest;

@RestController
@RequestMapping("/api/pages")
public class PageController {

    private final PageService pageService;
    private final CurrentUser currentUser;

    public PageController(PageService pageService, CurrentUser currentUser) {
        this.pageService = pageService;
        this.currentUser = currentUser;
    }

    @GetMapping("/tree")
    public List<PageTreeItem> tree() {
        return pageService.tree(currentUser.id());
    }

    @GetMapping("/{id}")
    public PageDetail get(@PathVariable("id") Long id) {
        return pageService.get(currentUser.id(), id);
    }

    @PostMapping
    public PageDetail create(@Valid @RequestBody CreatePageRequest request) {
        return pageService.create(currentUser.id(), request);
    }

    // 409면 {"error": 안내 문구, "current": 최신 PageDetail}. 최신본은 저장 트랜잭션이 끝난 뒤 새로 읽는다
    // (같은 트랜잭션 안에서 다시 읽으면 MySQL 반복 읽기 스냅샷 때문에 옛 내용이 나온다)
    @PutMapping("/{id}")
    public ResponseEntity<Object> update(@PathVariable("id") Long id, @Valid @RequestBody UpdatePageRequest request) {
        Long userId = currentUser.id();
        try {
            return ResponseEntity.ok(pageService.update(userId, id, request));
        } catch (PageConflictException e) {
            PageDetail current = pageService.get(userId, id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", e.getMessage());
            body.put("current", current);
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        }
    }

    @PatchMapping("/{id}/move")
    public PageDetail move(@PathVariable("id") Long id, @Valid @RequestBody MovePageRequest request) {
        return pageService.move(currentUser.id(), id, request);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable("id") Long id) {
        pageService.delete(currentUser.id(), id);
        return ResponseEntity.noContent().build();
    }
}
