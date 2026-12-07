package com.todtnwater.studynote.config;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.WebAttributes;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;

import com.todtnwater.studynote.auth.ActiveUserFilter;
import com.todtnwater.studynote.auth.WorkerKeyFilter;
import com.todtnwater.studynote.user.UserRepository;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    // 스크립트·스타일·이미지는 전부 우리 서버에서만 (Toast UI도 /vendor/toastui에 받아둠, scripts/fetch-vendor.sh).
    // <style> 태그·외부 스타일시트는 막고, 에디터가 팝업 위치·숨김에 쓰는 style="..." 속성만 허용한다
    // (Toast UI 3.2.2로 직접 확인: 이걸 막으면 마크다운 탭이 튀어나오고 팝업 위치가 틀어짐).
    // 이미지도 'self'라 style 속성으로 외부 주소를 불러와 정보를 빼내는 것은 불가능하다.
    private static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self'",
            "style-src-attr 'unsafe-inline'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "connect-src 'self'",
            "media-src 'self' blob:",
            "worker-src 'self' blob:",
            "object-src 'none'",
            "base-uri 'self'",
            "form-action 'self'",
            "frame-ancestors 'none'");

    // 녹음에 필요한 마이크·화면 공유만 이 사이트에 허용하고 나머지 기기 기능은 끈다.
    private static final String PERMISSIONS_POLICY =
            "microphone=(self), display-capture=(self), camera=(), geolocation=(), payment=(), usb=()";

    private static final Pattern JOIN_PATH = Pattern.compile("^/join/[A-Za-z0-9_-]{20,64}$");

    private static final String LOGIN_REQUIRED_JSON = "{\"error\":\"로그인이 필요합니다\"}";
    private static final String ACCESS_DENIED_JSON = "{\"error\":\"접근이 거부되었습니다\"}";
    private static final String WORKER_AUTH_FAILED_JSON = "{\"error\":\"워커 인증 실패\"}";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @Order(1)
    public SecurityFilterChain workerFilterChain(HttpSecurity http, AppProperties appProperties) throws Exception {
        http
                .securityMatcher("/api/worker/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .addFilterBefore(new WorkerKeyFilter(appProperties), UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().hasRole("WORKER"))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, WORKER_AUTH_FAILED_JSON))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, WORKER_AUTH_FAILED_JSON)));
        return http.build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain appFilterChain(HttpSecurity http, UserRepository userRepository) throws Exception {
        http
                .addFilterBefore(new ActiveUserFilter(userRepository), AuthorizationFilter.class)
                .headers(headers -> headers
                        // 컨트롤러가 직접 CSP를 넣은 응답(/files 등)은 그 값이 유지된다
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .referrerPolicy(referrer -> referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(Customizer.withDefaults())
                        // Cloudflare 터널 뒤라 서버는 http로 받지만 바깥은 항상 https라서 HSTS를 항상 보낸다.
                        // (http로 받은 응답의 HSTS는 브라우저가 무시하므로 LAN 접속에는 영향 없음)
                        .httpStrictTransportSecurity(hsts -> hsts
                                .requestMatcher(AnyRequestMatcher.INSTANCE)
                                .includeSubDomains(false)
                                .maxAgeInSeconds(31536000))
                        .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy", PERMISSIONS_POLICY)))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/login", "/signup", "/css/**", "/js/**", "/vendor/**", "/favicon.ico", "/error").permitAll()
                        // 공유 링크: 로그인 없이 읽기만 (토큰·주인 상태 검사는 ShareService가 한다)
                        .requestMatchers(HttpMethod.GET, "/s/**", "/api/public/**").permitAll()
                        .requestMatchers("/api/worker/**").denyAll()
                        // 녹음 API는 본인 녹음만 다룬다. 새 녹음 시작은 RecordingService가 녹음 권한(관리자·허용된 사용자)을 검사
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .anyRequest().hasRole("USER"))
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        // 항상 홈으로. 단 팀 초대 링크(/join/{token})를 열다가 로그인한 경우만 그 주소로 돌아간다
                        .successHandler((request, response, authentication) -> {
                            HttpSession session = request.getSession(false);
                            if (session != null) {
                                session.removeAttribute(WebAttributes.AUTHENTICATION_EXCEPTION);
                            }
                            response.sendRedirect(request.getContextPath() + loginTarget(request, response));
                        })
                        .failureHandler((request, response, exception) -> {
                            // 승인 대기·정지 계정은 비밀번호가 맞아도 DisabledException이 난다
                            String target = exception instanceof DisabledException ? "/login?pending" : "/login?error";
                            response.sendRedirect(request.getContextPath() + target);
                        })
                        .permitAll())
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login?logout")
                        .invalidateHttpSession(true)
                        .deleteCookies("JSESSIONID")
                        .permitAll())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(appAuthenticationEntryPoint())
                        .accessDeniedHandler(appAccessDeniedHandler()));
        return http.build();
    }

    private AuthenticationEntryPoint appAuthenticationEntryPoint() {
        LoginUrlAuthenticationEntryPoint loginEntryPoint = new LoginUrlAuthenticationEntryPoint("/login");
        return (request, response, authException) -> {
            if (isApiRequest(request)) {
                writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, LOGIN_REQUIRED_JSON);
            } else {
                loginEntryPoint.commence(request, response, authException);
            }
        };
    }

    private AccessDeniedHandler appAccessDeniedHandler() {
        AccessDeniedHandlerImpl defaultHandler = new AccessDeniedHandlerImpl();
        return (request, response, accessDeniedException) -> {
            if (isApiRequest(request)) {
                Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                boolean loggedIn = authentication != null
                        && authentication.isAuthenticated()
                        && !(authentication instanceof AnonymousAuthenticationToken);
                if (loggedIn) {
                    writeJson(response, HttpServletResponse.SC_FORBIDDEN, ACCESS_DENIED_JSON);
                } else {
                    writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, LOGIN_REQUIRED_JSON);
                }
            } else if (accessDeniedException instanceof CsrfException) {
                // 서버 재시작 등으로 세션이 바뀐 뒤 예전 화면에서 폼을 보내면 CSRF 토큰이 맞지 않는다.
                // 403 오류 화면 대신 로그인 화면으로 보낸다.
                String path = request.getRequestURI().substring(
                        request.getContextPath() == null ? 0 : request.getContextPath().length());
                String target = "/logout".equals(path) ? "/login?logout" : "/login?expired";
                response.sendRedirect(request.getContextPath() + target);
            } else {
                defaultHandler.handle(request, response, accessDeniedException);
            }
        };
    }

    private static String loginTarget(HttpServletRequest request, HttpServletResponse response) {
        HttpSessionRequestCache cache = new HttpSessionRequestCache();
        SavedRequest saved = cache.getRequest(request, response);
        if (saved == null) {
            return "/";
        }
        cache.removeRequest(request, response);
        try {
            String path = URI.create(saved.getRedirectUrl()).getPath();
            String contextPath = request.getContextPath();
            if (path != null && contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
                path = path.substring(contextPath.length());
            }
            if (path != null && JOIN_PATH.matcher(path).matches()) {
                return path;
            }
        } catch (IllegalArgumentException e) {
            // 이상한 주소는 무시하고 홈으로
        }
        return "/";
    }

    private static boolean isApiRequest(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        String path = (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath))
                ? uri.substring(contextPath.length())
                : uri;
        return path.startsWith("/api/");
    }

    private static void writeJson(HttpServletResponse response, int status, String body) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(body);
        response.getWriter().flush();
    }
}
