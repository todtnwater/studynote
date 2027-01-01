package com.todtnwater.studynote.admin;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.user.AppUserDetails;

/**
 * 마지막 로그인 시각. 시각 하나만 덮어쓰고 IP·기기·지난 기록은 남기지 않는다.
 * /api/admin/** 이라 관리자만 볼 수 있다 (SecurityConfig).
 */
@RestController
@RequestMapping("/api/admin/last-logins")
public class LastLoginController {

    private static final Logger log = LoggerFactory.getLogger(LastLoginController.class);

    private final JdbcTemplate jdbc;

    public LastLoginController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener
    public void onLogin(InteractiveAuthenticationSuccessEvent event) {
        if (!(event.getAuthentication().getPrincipal() instanceof AppUserDetails details)) {
            return;
        }
        try {
            jdbc.update("UPDATE users SET last_login_at = ? WHERE id = ?", LocalDateTime.now(), details.getId());
        } catch (RuntimeException e) {
            log.warn("마지막 로그인 시각 저장 실패 (로그인은 정상 처리): {}", e.toString());
        }
    }

    /** 사용자 번호 → 마지막 로그인 시각. 로그인한 적 없는 사용자는 빠진다. */
    @GetMapping
    public Map<Long, LocalDateTime> lastLogins() {
        Map<Long, LocalDateTime> result = new HashMap<>();
        jdbc.query("SELECT id, last_login_at FROM users WHERE last_login_at IS NOT NULL",
                rs -> {
                    result.put(rs.getLong(1), rs.getObject(2, LocalDateTime.class));
                });
        return result;
    }
}
