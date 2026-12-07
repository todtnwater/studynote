package com.todtnwater.studynote.importer;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.CurrentUser;

@RestController
@RequestMapping("/api/import")
public class NotionImportController {

    private final NotionImportService importService;
    private final CurrentUser currentUser;

    public NotionImportController(NotionImportService importService, CurrentUser currentUser) {
        this.importService = importService;
        this.currentUser = currentUser;
    }

    @PostMapping(value = "/notion", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<StartImportResponse> startNotion(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "parentId", required = false) Long parentId) {
        Long userId = currentUser.id();
        String importId = importService.start(userId, file, parentId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(new StartImportResponse(importId));
    }

    @GetMapping("/{importId}")
    public ImportStatus.ImportStatusResponse status(@PathVariable("importId") String importId) {
        return importService.status(currentUser.id(), importId);
    }

    public record StartImportResponse(String importId) {
    }
}
