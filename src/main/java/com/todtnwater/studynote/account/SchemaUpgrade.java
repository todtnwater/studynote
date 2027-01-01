package com.todtnwater.studynote.account;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * schema.sql은 CREATE TABLE IF NOT EXISTS라서 이미 있는 테이블에 새 컬럼을 넣지 못한다.
 * 서버가 뜰 때 빠진 컬럼만 확인해서 추가한다. 이미 있으면 아무것도 하지 않는다.
 */
@Component
public class SchemaUpgrade implements InitializingBean {

    private static final Logger log = LoggerFactory.getLogger(SchemaUpgrade.class);

    private final JdbcTemplate jdbc;

    public SchemaUpgrade(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // 스프링이 빈을 만들 때(웹 서버가 요청을 받기 전에) 실행된다.
    // schema.sql(spring.sql.init)은 DataSource 초기화 때 먼저 끝나 있다.
    @Override
    public void afterPropertiesSet() {
        addColumnIfMissing("users", "role",
                "ALTER TABLE users ADD COLUMN role VARCHAR(20) NOT NULL DEFAULT 'USER' AFTER display_name");
        addColumnIfMissing("users", "status",
                "ALTER TABLE users ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' AFTER role");
        addColumnIfMissing("users", "must_change_password",
                "ALTER TABLE users ADD COLUMN must_change_password TINYINT(1) NOT NULL DEFAULT 0 AFTER status");
        // 관리자가 허락한 일반 사용자만 녹음 가능 (관리자는 항상 가능). 기존 계정은 0 = 녹음 불가
        addColumnIfMissing("users", "can_record",
                "ALTER TABLE users ADD COLUMN can_record TINYINT(1) NOT NULL DEFAULT 0 AFTER must_change_password");
        // >>> v2
        // 마지막 로그인 시각 (시각만, IP·기기는 저장하지 않음)
        addColumnIfMissing("users", "last_login_at",
                "ALTER TABLE users ADD COLUMN last_login_at DATETIME NULL AFTER can_record");
        // <<< v2
        addColumnIfMissing("job", "started_at",
                "ALTER TABLE job ADD COLUMN started_at DATETIME NULL AFTER locked_at");
        // 팀 공유: 동시 편집 감지(version)와 만든 사람(created_by). 기존 페이지는 version 0, created_by NULL
        addColumnIfMissing("page", "version",
                "ALTER TABLE page ADD COLUMN version INT NOT NULL DEFAULT 0 AFTER sort_order");
        addColumnIfMissing("page", "created_by",
                "ALTER TABLE page ADD COLUMN created_by BIGINT NULL AFTER version");
        // 겹치는 녹음 조각: 앞쪽 겹침(lead_ms)·뒤쪽 겹침(tail_ms). 기존 조각은 0 = 겹침 없음
        addColumnIfMissing("recording_chunk", "lead_ms",
                "ALTER TABLE recording_chunk ADD COLUMN lead_ms INT NOT NULL DEFAULT 0 AFTER offset_ms");
        addColumnIfMissing("recording_chunk", "tail_ms",
                "ALTER TABLE recording_chunk ADD COLUMN tail_ms INT NOT NULL DEFAULT 0 AFTER lead_ms");
    }

    private void addColumnIfMissing(String table, String column, String ddl) {
        // 새로 설치하는 DB라면 아직 테이블이 없을 수 있다. 그때는 schema.sql이 새 컬럼까지 포함해 만들어 주므로 건너뛴다.
        Integer tableCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                Integer.class, table);
        if (tableCount == null || tableCount == 0) {
            return;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class, table, column);
        if (count != null && count == 0) {
            jdbc.execute(ddl);
            log.info("DB 컬럼 추가: {}.{}", table, column);
        }
    }
}
