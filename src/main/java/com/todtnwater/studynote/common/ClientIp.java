package com.todtnwater.studynote.common;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 실제 접속한 사람의 IP.
 * Cloudflare 터널로 들어오면 Cloudflare가 CF-Connecting-IP에 진짜 IP를 넣어준다
 * (방문자가 이 헤더를 직접 보내도 Cloudflare가 덮어쓴다).
 * 집 안(Tailscale·LAN)에서 바로 들어오면 그 헤더가 없으므로 연결된 주소를 쓴다.
 */
public final class ClientIp {

    private ClientIp() {
    }

    public static String of(HttpServletRequest request) {
        String cf = request.getHeader("CF-Connecting-IP");
        String ip = (cf != null && !cf.isBlank()) ? cf.trim() : request.getRemoteAddr();
        if (ip == null || ip.isBlank()) {
            return "unknown";
        }
        return ip.length() > 45 ? ip.substring(0, 45) : ip;
    }
}
