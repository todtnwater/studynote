package com.todtnwater.studynote.share;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

import jakarta.servlet.http.HttpServletResponse;

// 공유 링크 화면 (/s/{token}). 내용은 share.js가 공개 API로 불러온다.
@Controller
public class ShareViewController {

    private final ShareService shareService;

    public ShareViewController(ShareService shareService) {
        this.shareService = shareService;
    }

    @GetMapping("/s/{token}")
    public String view(@PathVariable("token") String token, Model model, HttpServletResponse response) {
        if (!shareService.isValid(token)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            model.addAttribute("status", 404);
            model.addAttribute("shareError", true);
            return "error";
        }
        model.addAttribute("token", token);
        return "share";
    }
}
