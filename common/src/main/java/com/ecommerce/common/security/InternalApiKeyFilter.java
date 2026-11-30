package com.ecommerce.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * 内部接口鉴权：路径含 {@code /internal/} 的请求必须携带正确的 {@code X-Internal-Token}。
 *
 * <p>背景：Feign 内部接口（扣库存、改支付状态）原本是 {@code permitAll}，靠"内网隔离"。
 * 但服务端口在宿主机上直接可达，任何拿到服务端口的人都能调
 * {@code PUT /api/product/internal/sku/stock/deduct} 把库存扣光。这里用服务间共享密钥
 * 把"网络位置"换成"凭证"，网关不会路由 /internal/ 前缀，外部也拿不到这个头。
 *
 * <p>校验通过后写入 {@code ROLE_INTERNAL}，配合 SecurityConfig 的
 * {@code hasRole("INTERNAL")} 使用，避免出现"过滤器放行了但 Security 又 401"。
 */
@Slf4j
public class InternalApiKeyFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Internal-Token";
    public static final String ROLE = "INTERNAL";

    private final InternalApiProperties properties;

    public InternalApiKeyFilter(InternalApiProperties properties) {
        this.properties = properties;
    }

    /** 内部路径判定：兼容 /internal/xxx 与 /api/xxx/internal/xxx 两种形态 */
    public static boolean isInternalPath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        return path.startsWith("/internal/") || path.contains("/internal/");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isInternalPath(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (properties.isEnabled() && !matches(request.getHeader(HEADER))) {
            log.warn("内部接口鉴权失败: uri={}, remote={}", request.getRequestURI(), request.getRemoteAddr());
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write("{\"code\":401,\"msg\":\"内部接口鉴权失败\",\"data\":null}");
            return;
        }

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("internal-service", null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + ROLE))));
        filterChain.doFilter(request, response);
    }

    /** 恒定时间比较，避免按字节比较泄露密钥前缀 */
    private boolean matches(String provided) {
        if (provided == null || properties.getKey() == null) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                properties.getKey().getBytes(StandardCharsets.UTF_8));
    }
}
