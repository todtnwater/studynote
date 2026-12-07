package com.todtnwater.studynote.share;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.share.ShareDtos.SharedPage;
import com.todtnwater.studynote.share.ShareDtos.SharedSite;
import com.todtnwater.studynote.upload.UploadService.StoredImage;

// 로그인 없이 공유 링크로 보는 API와 본문 이미지
@RestController
public class PublicShareController {

    private static final Set<String> INLINE_IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");

    private final ShareService shareService;

    public PublicShareController(ShareService shareService) {
        this.shareService = shareService;
    }

    @GetMapping("/api/public/shares/{token}")
    public ResponseEntity<SharedSite> site(@PathVariable("token") String token) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(shareService.site(token));
    }

    @GetMapping("/api/public/shares/{token}/pages/{pageId}")
    public ResponseEntity<SharedPage> page(@PathVariable("token") String token, @PathVariable("pageId") Long pageId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(shareService.page(token, pageId));
    }

    @GetMapping("/s/{token}/files/{fileId}")
    public ResponseEntity<Resource> file(@PathVariable("token") String token, @PathVariable("fileId") Long fileId) {
        StoredImage image = shareService.file(token, fileId);
        Resource resource = new FileSystemResource(image.path());
        String contentType = image.contentType() == null ? "" : image.contentType().toLowerCase();
        boolean inlineImage = INLINE_IMAGE_TYPES.contains(contentType);
        String fileName = image.originalName() == null || image.originalName().isBlank()
                ? "file-" + fileId
                : image.originalName();
        ContentDisposition disposition = (inlineImage ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(fileName, StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(inlineImage ? MediaType.parseMediaType(contentType) : MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox")
                .body(resource);
    }
}
