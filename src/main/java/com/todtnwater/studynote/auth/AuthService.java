package com.todtnwater.studynote.auth;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.config.AppProperties;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@Service
public class AuthService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{4,30}$");
    private static final int PASSWORD_MIN_LENGTH = 8;
    private static final int PASSWORD_MAX_BYTES = 72;
    private static final int DISPLAY_NAME_MAX_LENGTH = 50;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AppProperties appProperties;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, AppProperties appProperties) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.appProperties = appProperties;
    }

    public boolean isSignupEnabled() {
        // 가입이 꺼져 있어도 계정이 하나도 없으면 첫 계정 만들기는 허용한다.
        return appProperties.signupEnabled() || userRepository.count() == 0;
    }

    @Transactional
    public User signup(String username, String password, String displayName) {
        if (!isSignupEnabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "회원가입이 비활성화되어 있습니다");
        }

        String normalizedUsername = username == null ? "" : username.trim();
        if (!USERNAME_PATTERN.matcher(normalizedUsername).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "아이디는 4~30자의 영문, 숫자, 밑줄(_)만 사용할 수 있습니다");
        }

        if (password == null || password.length() < PASSWORD_MIN_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "비밀번호는 8자 이상이어야 합니다");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > PASSWORD_MAX_BYTES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "비밀번호가 너무 깁니다 (최대 72바이트)");
        }

        String normalizedDisplayName = displayName == null ? "" : displayName.trim();
        if (normalizedDisplayName.isEmpty()) {
            normalizedDisplayName = normalizedUsername;
        }
        if (normalizedDisplayName.codePointCount(0, normalizedDisplayName.length()) > DISPLAY_NAME_MAX_LENGTH
                || normalizedDisplayName.length() > DISPLAY_NAME_MAX_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "표시 이름은 1~50자여야 합니다");
        }

        if (userRepository.existsByUsername(normalizedUsername)) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 사용 중인 아이디입니다");
        }

        User user = new User(normalizedUsername, passwordEncoder.encode(password), normalizedDisplayName);
        if (userRepository.count() == 0) {
            // 첫 계정은 관리자, 바로 사용 가능
            user.setRole(User.ROLE_ADMIN);
            user.setStatus(User.STATUS_ACTIVE);
        } else {
            // 그 뒤 가입은 관리자 승인 대기
            user.setRole(User.ROLE_USER);
            user.setStatus(User.STATUS_PENDING);
        }
        try {
            return userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 사용 중인 아이디입니다");
        }
    }
}
