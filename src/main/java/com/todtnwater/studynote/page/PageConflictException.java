package com.todtnwater.studynote.page;

// 저장하려는 사이 다른 사람(또는 다른 탭)이 먼저 저장함. 컨트롤러가 409 + 최신본으로 바꾼다.
public class PageConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public PageConflictException() {
        super("다른 사람이 먼저 수정했습니다. 최신 내용을 확인한 뒤 다시 저장하세요");
    }
}
