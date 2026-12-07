package com.todtnwater.studynote.admin;

/** status(ACTIVE/DISABLED)와 canRecord(녹음 허용) 중 보낸 것만 바꾼다 */
public record AdminUserUpdateRequest(String status, Boolean canRecord) {
}
