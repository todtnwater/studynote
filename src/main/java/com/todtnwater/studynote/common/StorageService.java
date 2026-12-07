package com.todtnwater.studynote.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.todtnwater.studynote.config.AppProperties;

@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);

    private final Path root;

    public StorageService(AppProperties props) {
        this.root = Paths.get(props.storageDir()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new IllegalStateException("저장소 폴더를 만들 수 없습니다: " + root, e);
        }
        log.info("파일 저장소: {}", root);
    }

    public String store(String category, MultipartFile file, String extension) {
        Path target = newTarget(category, extension);
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "파일 저장에 실패했습니다");
        }
        return toRelative(target);
    }

    public String storeBytes(String category, byte[] data, String extension) {
        Path target = newTarget(category, extension);
        try {
            Files.write(target, data);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "파일 저장에 실패했습니다");
        }
        return toRelative(target);
    }

    public Path resolve(String relativePath) {
        Path resolved = root.resolve(relativePath).normalize();
        if (!resolved.startsWith(root)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "잘못된 파일 경로입니다");
        }
        return resolved;
    }

    public void deleteQuietly(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(resolve(relativePath));
        } catch (Exception e) {
            log.warn("파일 삭제 실패: {}", relativePath, e);
        }
    }

    private Path newTarget(String category, String extension) {
        if (category == null || !category.matches("[a-z0-9_-]+")) {
            throw new IllegalArgumentException("잘못된 카테고리: " + category);
        }
        String ext = (extension == null || extension.isBlank()) ? "bin" : extension.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
        LocalDate today = LocalDate.now();
        Path dir = root.resolve(category)
                .resolve(String.valueOf(today.getYear()))
                .resolve(String.format("%02d", today.getMonthValue()));
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "저장 폴더를 만들 수 없습니다");
        }
        return dir.resolve(UUID.randomUUID() + "." + ext);
    }

    private String toRelative(Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }
}
