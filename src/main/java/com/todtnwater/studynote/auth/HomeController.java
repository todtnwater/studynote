package com.todtnwater.studynote.auth;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.todtnwater.studynote.common.CurrentUser;

@Controller
public class HomeController {

    private final CurrentUser currentUser;

    public HomeController(CurrentUser currentUser) {
        this.currentUser = currentUser;
    }

    @GetMapping("/")
    public String home(Model model) {
        model.addAttribute("displayName", currentUser.details().getDisplayName());
        model.addAttribute("isAdmin", currentUser.details().isAdmin());
        return "app";
    }
}
