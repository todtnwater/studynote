package com.todtnwater.studynote.auth;

import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 같은 IP에서 24시간 동안 가입 신청을 MAX_PER_DAY건까지만 받는다. */
@Service
public class SignupLimiter {

    public static final int MAX_PER_DAY = 30;

    private static final Logger log = LoggerFactory.getLogger(SignupLimiter.class);

    private final JdbcTemplate jdbc;

    public SignupLimiter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isBlocked(String ip) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM signup_attempt WHERE ip = ? AND created_at > ?",
                Integer.class, ip, LocalDateTime.now().minusHours(24));
        boolean blocked = count != null && count >= MAX_PER_DAY;
        if (blocked) {
            log.warn("가입 신청 제한에 걸림: ip={}, 24시간 내 {}건", ip, count);
        }
        return blocked;
    }

    public void record(String ip) {
        jdbc.update("INSERT INTO signup_attempt (ip, created_at) VALUES (?, ?)", ip, LocalDateTime.now());
    }

    /** 이틀 지난 기록은 매일 새벽 4시에 지운다. */
    @Scheduled(cron = "0 0 4 * * *")
    public void cleanup() {
        int removed = jdbc.update("DELETE FROM signup_attempt WHERE created_at < ?", LocalDateTime.now().minusDays(2));
        if (removed > 0) {
            log.info("오래된 가입 신청 기록 {}건 삭제", removed);
        }
    }
}
