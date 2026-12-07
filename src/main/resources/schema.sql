CREATE TABLE IF NOT EXISTS users (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(30)  NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    display_name  VARCHAR(50)  NOT NULL,
    role          VARCHAR(20)  NOT NULL DEFAULT 'USER',
    status        VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
    must_change_password TINYINT(1) NOT NULL DEFAULT 0,
    can_record    TINYINT(1)   NOT NULL DEFAULT 0,
    created_at    DATETIME     NOT NULL,
    UNIQUE KEY uk_users_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS page (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id     BIGINT       NOT NULL,
    parent_id   BIGINT       NULL,
    title       VARCHAR(200) NOT NULL,
    content     LONGTEXT     NOT NULL,
    sort_order  INT          NOT NULL DEFAULT 0,
    version     INT          NOT NULL DEFAULT 0,
    created_by  BIGINT       NULL,
    created_at  DATETIME     NOT NULL,
    updated_at  DATETIME     NOT NULL,
    INDEX idx_page_user_parent (user_id, parent_id, sort_order),
    FULLTEXT INDEX ft_page (title, content) WITH PARSER ngram
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS upload_file (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    stored_path   VARCHAR(500) NOT NULL,
    original_name VARCHAR(255) NOT NULL,
    content_type  VARCHAR(100) NOT NULL,
    size_bytes    BIGINT       NOT NULL,
    created_at    DATETIME     NOT NULL,
    INDEX idx_upload_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS recording (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    page_id         BIGINT       NULL,
    title           VARCHAR(200) NOT NULL,
    mode            VARCHAR(10)  NOT NULL,
    language        VARCHAR(5)   NULL,
    status          VARCHAR(20)  NOT NULL,
    started_at      DATETIME     NOT NULL,
    ended_at        DATETIME     NULL,
    expected_chunks INT          NULL,
    transcript      LONGTEXT     NULL,
    summary         LONGTEXT     NULL,
    error           TEXT         NULL,
    last_chunk_at   DATETIME     NULL,
    INDEX idx_recording_user (user_id, started_at),
    INDEX idx_recording_page (page_id),
    INDEX idx_recording_status (status),
    FULLTEXT INDEX ft_recording (title, transcript, summary) WITH PARSER ngram
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS recording_chunk (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    recording_id      BIGINT       NOT NULL,
    seq               INT          NOT NULL,
    offset_ms         BIGINT       NOT NULL,
    lead_ms           INT          NOT NULL DEFAULT 0,
    tail_ms           INT          NOT NULL DEFAULT 0,
    audio_path        VARCHAR(500) NULL,
    size_bytes        BIGINT       NOT NULL,
    text              LONGTEXT     NULL,
    detected_language VARCHAR(10)  NULL,
    status            VARCHAR(20)  NOT NULL,
    created_at        DATETIME     NOT NULL,
    UNIQUE KEY uk_chunk_recording_seq (recording_id, seq),
    INDEX idx_chunk_status (recording_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS job (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    type        VARCHAR(20)  NOT NULL,
    ref_id      BIGINT       NOT NULL,
    status      VARCHAR(20)  NOT NULL,
    priority    INT          NOT NULL DEFAULT 0,
    attempts    INT          NOT NULL DEFAULT 0,
    locked_by   VARCHAR(100) NULL,
    locked_at   DATETIME     NULL,
    started_at  DATETIME     NULL,
    error       TEXT         NULL,
    created_at  DATETIME     NOT NULL,
    updated_at  DATETIME     NOT NULL,
    INDEX idx_job_claim (status, priority, created_at),
    INDEX idx_job_ref (type, ref_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS page_share (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    page_id           BIGINT       NOT NULL,
    user_id           BIGINT       NOT NULL,
    token             VARCHAR(64)  NOT NULL,
    include_children  BOOLEAN      NOT NULL DEFAULT 1,
    created_at        DATETIME     NOT NULL,
    UNIQUE KEY uk_page_share_page (page_id),
    UNIQUE KEY uk_page_share_token (token),
    INDEX idx_page_share_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS signup_attempt (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    ip          VARCHAR(45)  NOT NULL,
    created_at  DATETIME     NOT NULL,
    INDEX idx_signup_attempt_ip_time (ip, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS page_invite (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    page_id     BIGINT       NOT NULL,
    owner_id    BIGINT       NOT NULL,
    token       VARCHAR(64)  NOT NULL,
    created_at  DATETIME     NOT NULL,
    UNIQUE KEY uk_page_invite_page (page_id),
    UNIQUE KEY uk_page_invite_token (token),
    INDEX idx_page_invite_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS page_member (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    page_id     BIGINT       NOT NULL,
    user_id     BIGINT       NOT NULL,
    role        VARCHAR(10)  NOT NULL,
    status      VARCHAR(10)  NOT NULL,
    created_at  DATETIME     NOT NULL,
    decided_at  DATETIME     NULL,
    UNIQUE KEY uk_page_member_page_user (page_id, user_id),
    INDEX idx_page_member_user_status (user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
