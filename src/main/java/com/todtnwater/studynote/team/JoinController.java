package com.todtnwater.studynote.team;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

import com.todtnwater.studynote.common.ApiException;
import com.todtnwater.studynote.common.CurrentUser;
import com.todtnwater.studynote.team.TeamDtos.JoinView;

import jakarta.servlet.http.HttpServletResponse;

// 팀 초대 링크 화면 (/join/{token}). 로그인이 필요하고, 로그인 전이면 로그인 뒤 이 주소로 돌아온다.
@Controller
public class JoinController {

    private final TeamService teamService;
    private final CurrentUser currentUser;

    public JoinController(TeamService teamService, CurrentUser currentUser) {
        this.teamService = teamService;
        this.currentUser = currentUser;
    }

    @GetMapping("/join/{token}")
    public String view(@PathVariable("token") String token, Model model, HttpServletResponse response) {
        JoinView join = teamService.joinInfo(token, currentUser.id());
        if (join == null) {
            return notFound(model, response);
        }
        if ("OWN".equals(join.state()) || "ACTIVE".equals(join.state())) {
            return "redirect:/#/pages/" + join.pageId();
        }
        model.addAttribute("join", join);
        model.addAttribute("token", token);
        return "join";
    }

    @PostMapping("/join/{token}")
    public String request(@PathVariable("token") String token, Model model, HttpServletResponse response) {
        Long userId = currentUser.id();
        JoinView join;
        try {
            join = teamService.requestJoin(token, userId);
        } catch (ApiException e) {
            if (e.getStatus() == HttpStatus.NOT_FOUND) {
                return notFound(model, response);
            }
            JoinView info = teamService.joinInfo(token, userId);
            if (info == null) {
                return notFound(model, response);
            }
            response.setStatus(e.getStatus().value());
            model.addAttribute("join", info);
            model.addAttribute("token", token);
            model.addAttribute("error", e.getMessage());
            return "join";
        }
        if ("OWN".equals(join.state()) || "ACTIVE".equals(join.state())) {
            return "redirect:/#/pages/" + join.pageId();
        }
        // 새로고침으로 다시 보내지 않게 GET으로 돌린다 (토큰은 위에서 형식 검사를 통과함)
        return "redirect:/join/" + token;
    }

    private String notFound(Model model, HttpServletResponse response) {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        model.addAttribute("status", 404);
        model.addAttribute("joinError", true);
        return "error";
    }
}
