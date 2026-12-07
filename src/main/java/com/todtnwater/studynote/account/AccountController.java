package com.todtnwater.studynote.account;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@RestController
@RequestMapping("/api/me")
public class AccountController {

    public record MeResponse(String username, String displayName, boolean admin, boolean mustChangePassword) {
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
    }

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final CurrentUser currentUser;

    public AccountController(UserRepository userRepository, PasswordEncoder passwordEncoder, CurrentUser currentUser) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.currentUser = currentUser;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public MeResponse me() {
        User user = load();
        return new MeResponse(user.getUsername(), user.getDisplayName(), user.isAdmin(), user.isMustChangePassword());
    }

    @PostMapping("/password")
    @Transactional
    public ResponseEntity<Map<String, Boolean>> changePassword(@RequestBody ChangePasswordRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다");
        }
        User user = load();
        String current = request.currentPassword() == null ? "" : request.currentPassword();
        if (!passwordEncoder.matches(current, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "현재 비밀번호가 올바르지 않습니다");
        }
        String next = request.newPassword();
        PasswordPolicy.validate(next);
        if (passwordEncoder.matches(next, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "지금 비밀번호와 다른 비밀번호를 쓰세요");
        }
        user.setPasswordHash(passwordEncoder.encode(next));
        user.setMustChangePassword(false);
        userRepository.save(user);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private User load() {
        return userRepository.findById(currentUser.id())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다"));
    }
}
