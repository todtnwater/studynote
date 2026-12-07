package com.todtnwater.studynote.admin;

import java.time.LocalDateTime;

public record AdminUserView(
        Long id,
        String username,
        String displayName,
        String role,
        String status,
        LocalDateTime createdAt,
        long pageCount,
        boolean self,
        boolean canRecord) {
}
