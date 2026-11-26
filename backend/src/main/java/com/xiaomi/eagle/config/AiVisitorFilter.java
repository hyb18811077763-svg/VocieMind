package com.xiaomi.eagle.config;

import com.xiaomi.eagle.ai.conversation.AiConversationService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 匿名访问者标识：EAGLE_AI_VISITOR 只存随机值，服务端只保留它的 SHA-256。
 *
 * <p>只对 /api/ai 生效，cookie Path 也限制在 /api/ai，避免全站携带；
 * 不接受 body/query 里的 ownerId，UUID 不是权限。
 */
@Component
@RequiredArgsConstructor
public class AiVisitorFilter extends OncePerRequestFilter {

    public static final String COOKIE = "EAGLE_AI_VISITOR";
    public static final String ATTR = "eagleOwnerHash";

    private final AiConversationService conversationService;
    private final SecureRandom random = new SecureRandom();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/ai");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String value = readCookie(request);
        String owner = conversationService.ownerHash(value);
        if (owner == null) {
            value = newValue();
            owner = conversationService.ownerHash(value);
            Cookie cookie = new Cookie(COOKIE, value);
            cookie.setHttpOnly(true);
            cookie.setPath("/api/ai");
            cookie.setMaxAge(60 * 60 * 24 * 30);
            cookie.setSecure(request.isSecure());
            cookie.setAttribute("SameSite", "Lax");
            response.addCookie(cookie);
        }
        request.setAttribute(ATTR, owner);
        chain.doFilter(request, response);
    }

    private String readCookie(HttpServletRequest request) {
        if (request.getCookies() == null) {
            return null;
        }
        for (Cookie c : request.getCookies()) {
            if (COOKIE.equals(c.getName()) && StringUtils.hasText(c.getValue())) {
                return c.getValue();
            }
        }
        return null;
    }

    private String newValue() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
