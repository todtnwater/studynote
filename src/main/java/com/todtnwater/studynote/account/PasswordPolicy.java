package com.todtnwater.studynote.account;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import org.springframework.http.HttpStatus;

import com.todtnwater.studynote.common.ApiException;

public final class PasswordPolicy {

    public static final int MIN_LENGTH = 8;
    public static final int MAX_BYTES = 72;

    // 헷갈리는 글자(0 O o 1 l I)는 뺐다
    private static final char[] TEMP_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordPolicy() {
    }

    public static void validate(String password) {
        if (password == null || password.length() < MIN_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "비밀번호는 8자 이상이어야 합니다");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "비밀번호가 너무 깁니다 (최대 72바이트)");
        }
    }

    public static String generateTemporary() {
        StringBuilder sb = new StringBuilder(12);
        for (int i = 0; i < 12; i++) {
            sb.append(TEMP_CHARS[RANDOM.nextInt(TEMP_CHARS.length)]);
        }
        return sb.toString();
    }
}
