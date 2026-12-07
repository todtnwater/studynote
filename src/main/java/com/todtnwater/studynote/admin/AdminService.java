package com.todtnwater.studynote.admin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.security.crypto.password.PasswordEncoder;

import com.todtnwater.studynote.account.PasswordPolicy;
import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

import jakarta.persistence.EntityManager;

@Service
public class AdminService {

    private final UserRepository userRepository;
    private final EntityManager entityManager;
    private final PasswordEncoder passwordEncoder;

    public AdminService(UserRepository userRepository, EntityManager entityManager, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.entityManager = entityManager;
        this.passwordEncoder = passwordEncoder;
    }

    /** 임시 비밀번호를 만들어 돌려준다. 그 사용자는 다음 로그인 때 비밀번호를 바꿔야 한다. */
    @Transactional
    public String resetPassword(Long currentUserId, Long targetId) {
        User target = findTarget(currentUserId, targetId);
        if (User.STATUS_PENDING.equals(target.getStatus())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "승인 대기 중인 계정은 먼저 승인하세요");
        }
        String temporary = PasswordPolicy.generateTemporary();
        target.setPasswordHash(passwordEncoder.encode(temporary));
        target.setMustChangePassword(true);
        userRepository.save(target);
        return temporary;
    }

    @Transactional(readOnly = true)
    public List<AdminUserView> listUsers(Long currentUserId) {
        Map<Long, Long> pageCounts = new HashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager
                .createNativeQuery("SELECT user_id, COUNT(*) FROM page GROUP BY user_id")
                .getResultList();
        for (Object[] row : rows) {
            pageCounts.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        List<AdminUserView> result = new ArrayList<>();
        for (User u : userRepository.findAllByOrderByCreatedAtAsc()) {
            result.add(new AdminUserView(
                    u.getId(),
                    u.getUsername(),
                    u.getDisplayName(),
                    u.getRole(),
                    u.getStatus(),
                    u.getCreatedAt(),
                    pageCounts.getOrDefault(u.getId(), 0L),
                    u.getId().equals(currentUserId),
                    u.mayRecord()));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public long countPending() {
        return userRepository.countByStatus(User.STATUS_PENDING);
    }

    @Transactional
    public AdminUserView update(Long currentUserId, Long targetId, String status, Boolean canRecord) {
        if (status == null && canRecord == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "바꿀 내용이 없습니다");
        }
        if (status != null && !User.STATUS_ACTIVE.equals(status) && !User.STATUS_DISABLED.equals(status)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "상태는 ACTIVE 또는 DISABLED만 가능합니다");
        }
        User target = findTarget(currentUserId, targetId);
        if (status != null) {
            target.setStatus(status);
        }
        if (canRecord != null) {
            if (canRecord && User.STATUS_PENDING.equals(target.getStatus())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "승인 대기 중인 계정은 먼저 승인하세요");
            }
            target.setCanRecord(canRecord);
        }
        userRepository.save(target);
        return new AdminUserView(target.getId(), target.getUsername(), target.getDisplayName(),
                target.getRole(), target.getStatus(), target.getCreatedAt(), countPages(target.getId()), false,
                target.mayRecord());
    }

    @Transactional
    public void rejectPending(Long currentUserId, Long targetId) {
        User target = findTarget(currentUserId, targetId);
        if (!User.STATUS_PENDING.equals(target.getStatus())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "승인 대기 중인 계정만 거절할 수 있습니다. 사용 중인 계정은 정지하세요");
        }
        userRepository.delete(target);
    }

    private User findTarget(Long currentUserId, Long targetId) {
        if (targetId.equals(currentUserId)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "자기 계정은 바꿀 수 없습니다");
        }
        User target = userRepository.findById(targetId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "사용자를 찾을 수 없습니다"));
        if (target.isAdmin()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "관리자 계정은 바꿀 수 없습니다");
        }
        return target;
    }

    private long countPages(Long userId) {
        Number n = (Number) entityManager
                .createNativeQuery("SELECT COUNT(*) FROM page WHERE user_id = :userId")
                .setParameter("userId", userId)
                .getSingleResult();
        return n.longValue();
    }
}
