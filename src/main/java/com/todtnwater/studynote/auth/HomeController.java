package com.todtnwater.studynote.auth;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.user.User;
import com.todtnwater.studynote.user.UserRepository;

@Controller
public class HomeController {

    private final CurrentUser currentUser;
    private final UserRepository userRepository;

    public HomeController(CurrentUser currentUser, UserRepository userRepository) {
        this.currentUser = currentUser;
        this.userRepository = userRepository;
    }

    @GetMapping("/")
    public String home(Model model) {
        model.addAttribute("displayName", currentUser.details().getDisplayName());
        model.addAttribute("isAdmin", currentUser.details().isAdmin());
        // 녹음 허용은 로그인 뒤에도 관리자가 바꿀 수 있어서 세션이 아니라 DB에서 매번 읽는다
        boolean canRecord = userRepository.findById(currentUser.id()).map(User::mayRecord).orElse(false);
        model.addAttribute("canRecord", canRecord);
        return "app";
    }
}
