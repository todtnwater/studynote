package com.todtnwater.studynote.search;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.todtnwater.studynote.common.CurrentUser;

@RestController
public class SearchController {

    private final SearchService searchService;
    private final CurrentUser currentUser;

    public SearchController(SearchService searchService, CurrentUser currentUser) {
        this.searchService = searchService;
        this.currentUser = currentUser;
    }

    @GetMapping("/api/search")
    public List<SearchResult> search(@RequestParam(name = "q", required = false, defaultValue = "") String q) {
        Long userId = currentUser.id();
        if (q.trim().length() < 2 || q.length() > 200) {
            return List.of();
        }
        return searchService.search(userId, q);
    }
}
