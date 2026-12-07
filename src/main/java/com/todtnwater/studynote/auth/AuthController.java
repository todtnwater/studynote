package com.todtnwater.studynote.auth;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import jakarta.servlet.http.HttpServletRequest;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.ClientIp;
import com.todtnwater.studynote.user.User;

@Controller
public class AuthController {

    private final AuthService authService;
    private final SignupLimiter signupLimiter;

    public AuthController(AuthService authService, SignupLimiter signupLimiter) {
        this.authService = authService;
        this.signupLimiter = signupLimiter;
    }

    @GetMapping("/login")
    public String login(Model model) {
        if (isLoggedIn()) {
            return "redirect:/";
        }
        model.addAttribute("signupEnabled", authService.isSignupEnabled());
        return "login";
    }

    @GetMapping("/signup")
    public String signupForm(Model model) {
        if (!authService.isSignupEnabled()) {
            return "redirect:/login";
        }
        if (isLoggedIn()) {
            return "redirect:/";
        }
        model.addAttribute("username", "");
        model.addAttribute("displayName", "");
        return "signup";
    }

    @PostMapping("/signup")
    public String signup(
            @RequestParam(name = "username", required = false, defaultValue = "") String username,
            @RequestParam(name = "password", required = false, defaultValue = "") String password,
            @RequestParam(name = "passwordConfirm", required = false, defaultValue = "") String passwordConfirm,
            @RequestParam(name = "displayName", required = false, defaultValue = "") String displayName,
            HttpServletRequest request,
            Model model) {
        if (!authService.isSignupEnabled()) {
            return "redirect:/login";
        }

        String ip = ClientIp.of(request);
        if (signupLimiter.isBlocked(ip)) {
            return signupError(model, "이 네트워크에서 오늘 가입 신청이 너무 많습니다. 내일 다시 시도하거나 관리자에게 문의하세요",
                    username, displayName);
        }

        if (!password.equals(passwordConfirm)) {
            return signupError(model, "비밀번호 확인이 일치하지 않습니다", username, displayName);
        }

        User created;
        try {
            created = authService.signup(username, password, displayName);
        } catch (ApiException e) {
            return signupError(model, e.getMessage(), username, displayName);
        }
        signupLimiter.record(ip);
        if (User.STATUS_PENDING.equals(created.getStatus())) {
            return "redirect:/login?applied";
        }
        return "redirect:/login?signup";
    }

    private String signupError(Model model, String message, String username, String displayName) {
        model.addAttribute("error", message);
        model.addAttribute("username", username);
        model.addAttribute("displayName", displayName);
        return "signup";
    }

    private boolean isLoggedIn() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
    }
}
