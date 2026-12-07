package com.todtnwater.studynote.page;

// 페이지 접근 수준. 순서가 곧 강도 (NONE < VIEW < EDIT < OWNER).
public enum AccessLevel {
    NONE,
    VIEW,
    EDIT,
    OWNER;

    public boolean atLeast(AccessLevel other) {
        return this.ordinal() >= other.ordinal();
    }

    public static AccessLevel max(AccessLevel a, AccessLevel b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    // page_member.role 문자열 → 수준 (모르는 값은 NONE)
    public static AccessLevel ofRole(String role) {
        if ("EDIT".equals(role)) {
            return EDIT;
        }
        if ("VIEW".equals(role)) {
            return VIEW;
        }
        return NONE;
    }
}
