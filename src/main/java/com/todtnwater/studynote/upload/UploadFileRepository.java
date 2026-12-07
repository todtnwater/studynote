package com.todtnwater.studynote.upload;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface UploadFileRepository extends JpaRepository<UploadFile, Long> {

    Optional<UploadFile> findByIdAndUserId(Long id, Long userId);
}
