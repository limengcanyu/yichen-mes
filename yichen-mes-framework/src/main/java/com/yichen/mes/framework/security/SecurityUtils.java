package com.yichen.mes.framework.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 安全上下文工具：获取当前登录用户 ID（JWT 过滤器注入 principal）
 */
public final class SecurityUtils {

    private SecurityUtils() {
    }

    /** 当前登录用户 ID；系统内部调用（无 HTTP 上下文）返回 null */
    public static Long currentUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return (auth != null && auth.getPrincipal() instanceof Long id) ? id : null;
    }
}
