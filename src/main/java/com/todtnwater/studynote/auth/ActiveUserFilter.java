package com.todtnwater.studynote.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.todtnwater.studynote.user.AppUserDetails;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 로그인 중에 관리자가 계정을 정지하면 다음 요청부터 바로 막는다.
 * 세션에 들어 있는 로그인 정보는 로그인 시점 것이라 DB 상태를 매 요청 다시 확인한다 (PK 조회 1번).
 */
public class ActiveUserFilter extends OncePerRequestFilter {

    // 계정 상태를 DB에서 다시 읽는 간격. 관리자가 정지하면 최대 이 시간 안에 막힌다.
    private static final long CHECK_INTERVAL_MS = 30_000;

    private final UserRepository userRepository;
    private final Map<Long, long[]> cache = new ConcurrentHashMap<>();

    public ActiveUserFilter(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(
                request.getContextPath() == null ? 0 : request.getContextPath().length());
        return path.startsWith("/css/") || path.startsWith("/js/") || path.startsWith("/vendor/")
                || path.equals("/favicon.ico");
    }

    private boolean isActive(Long userId) {
        long now = System.currentTimeMillis();
        long[] entry = cache.get(userId);
        if (entry != null && now - entry[0] < CHECK_INTERVAL_MS) {
            return entry[1] == 1L;
        }
        boolean active = userRepository.findById(userId)
                .map(u -> User.STATUS_ACTIVE.equals(u.getStatus()))
                .orElse(false);
        cache.put(userId, new long[] { now, active ? 1L : 0L });
        if (cache.size() > 10_000) {
            cache.clear();
        }
        return active;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AppUserDetails details) {
            if (!isActive(details.getId())) {
                SecurityContextHolder.clearContext();
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
                String path = request.getRequestURI().substring(
                        request.getContextPath() == null ? 0 : request.getContextPath().length());
                if (path.startsWith("/api/")) {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"error\":\"로그인이 필요합니다\"}");
                } else {
                    response.sendRedirect(request.getContextPath() + "/login?pending");
                }
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
