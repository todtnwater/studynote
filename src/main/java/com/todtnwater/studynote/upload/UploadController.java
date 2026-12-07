package com.todtnwater.studynote.upload;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.upload.UploadService.StoredImage;

@RestController
public class UploadController {

    // 브라우저 안에서 바로 보여줘도 되는 형식. 나머지(html, svg, pdf, zip 등)는 전부 다운로드로만 내려준다.
    private static final Set<String> INLINE_IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");

    private final UploadService uploadService;
    private final CurrentUser currentUser;

    public UploadController(UploadService uploadService, CurrentUser currentUser) {
        this.uploadService = uploadService;
        this.currentUser = currentUser;
    }

    @PostMapping(value = "/api/uploads/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public UploadResponse uploadImage(@RequestParam("file") MultipartFile file) {
        UploadFile saved = uploadService.storeImage(currentUser.id(), file);
        return new UploadResponse("/files/" + saved.getId());
    }

    @GetMapping("/files/{id}")
    public ResponseEntity<Resource> getFile(@PathVariable("id") Long id) {
        StoredImage image = uploadService.loadForViewer(currentUser.id(), id);
        Resource resource = new FileSystemResource(image.path());
        String contentType = image.contentType() == null ? "" : image.contentType().toLowerCase();
        boolean inlineImage = INLINE_IMAGE_TYPES.contains(contentType);
        String fileName = image.originalName() == null || image.originalName().isBlank()
                ? "file-" + id
                : image.originalName();
        ContentDisposition disposition = (inlineImage ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(fileName, StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(inlineImage ? MediaType.parseMediaType(contentType) : MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .cacheControl(CacheControl.maxAge(86400, TimeUnit.SECONDS).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox")
                .body(resource);
    }

    public record UploadResponse(String url) {
    }
}
