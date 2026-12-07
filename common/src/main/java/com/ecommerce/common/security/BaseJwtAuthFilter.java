package com.ecommerce.common.security;

import com.ecommerce.common.JwtUtil;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 业务服务统一的 JWT 鉴权过滤器基类。
 *
 * <p>原来 5 个服务各有一份 60~100 行的 {@code JwtAuthFilter}，逻辑已经开始漂移
 * （有的填 SecurityContext 有的不填、有的解析 role 有的不解析）。这里收敛成一份，
 * 各服务只实现自己的匿名白名单 {@link #isPublicRequest(HttpServletRequest)}。
 *
 * <p>三个容易踩的点：
 * <ul>
 *   <li>解析失败才 401，<b>下游业务异常不能被 catch 成 401</b>——否则
 *       GlobalExceptionHandler 永远收不到异常，排查时会被伪装成鉴权问题；</li>
 *   <li>必须把身份写入 SecurityContext，否则 {@code anyRequest().authenticated()} 永远不通过；</li>
 *   <li>角色从 token 的 {@code role} claim 取，映射成 ROLE_ADMIN 供方法级鉴权使用。</li>
 * </ul>
 */
@Slf4j
public abstract class BaseJwtAuthFilter extends OncePerRequestFilter {

    public static final String ATTR_USER_ID = "userId";
    public static final String ATTR_ROLE = "role";
    public static final String BLACKLIST_PREFIX = "token:blacklist:";

    private static final String BEARER_PREFIX = "Bearer ";

    private final RedisTemplate<String, Object> redisTemplate;

    protected BaseJwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /** 各服务的匿名白名单，必须与自身 SecurityConfig.permitAll 保持一致 */
    protected abstract boolean isPublicRequest(HttpServletRequest request);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        // 内部接口由 InternalApiKeyFilter 用共享密钥鉴权，不参与用户 JWT 校验
        return InternalApiKeyFilter.isInternalPath(path) || isPublicRequest(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            writeUnauthorized(response, "未登录");
            return;
        }

        String token = header.substring(BEARER_PREFIX.length()).trim();
        Long userId;
        String role;
        try {
            if (redisTemplate != null
                    && Boolean.TRUE.equals(redisTemplate.hasKey(BLACKLIST_PREFIX + token))) {
                writeUnauthorized(response, "Token已失效");
                return;
            }
            Claims claims = JwtUtil.parseToken(token);
            if (!"access".equals(claims.get("type", String.class))) {
                writeUnauthorized(response, "Token类型无效");
                return;
            }
            userId = Long.parseLong(claims.getSubject());
            role = claims.get("role", String.class);
        } catch (Exception e) {
            // 只有「解析/黑名单」失败才 401；下游异常交给全局异常处理器
            log.warn("JWT 鉴权失败: uri={}, reason={}", request.getRequestURI(), e.getMessage());
            writeUnauthorized(response, "Token无效或已过期");
            return;
        }

        request.setAttribute(ATTR_USER_ID, userId);
        request.setAttribute(ATTR_ROLE, role);

        List<SimpleGrantedAuthority> authorities = new ArrayList<>(2);
        authorities.add(new SimpleGrantedAuthority("ROLE_USER"));
        if ("ADMIN".equals(role) || "SUPER_ADMIN".equals(role)) {
            authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null, authorities));

        // 放到 try 外：业务代码抛出的异常必须原样向上抛，不能被鉴权过滤器吞掉
        filterChain.doFilter(request, response);
    }

    private void writeUnauthorized(HttpServletResponse response, String msg) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=utf-8");
        response.getWriter().write("{\"code\":401,\"msg\":\"" + msg + "\",\"data\":null}");
    }
}
