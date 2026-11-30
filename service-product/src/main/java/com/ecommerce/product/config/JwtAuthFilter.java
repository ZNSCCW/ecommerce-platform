package com.ecommerce.product.config;

import com.ecommerce.common.security.BaseJwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.util.AntPathMatcher;

/**
 * 商品服务鉴权：浏览类 GET 与 ES 搜索匿名可用，其余（写操作）必须登录，
 * 写操作的"管理员"约束由 Controller 上的 @PreAuthorize 完成。
 */
public class JwtAuthFilter extends BaseJwtAuthFilter {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    public JwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        super(redisTemplate);
    }

    @Override
    protected boolean isPublicRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        String method = request.getMethod();

        if ("GET".equalsIgnoreCase(method)) {
            return MATCHER.match("/api/product/spu/**", path) || MATCHER.match("/spu/**", path)
                    || MATCHER.match("/api/product/category/**", path) || MATCHER.match("/category/**", path)
                    || MATCHER.match("/api/product/sku/**", path) || MATCHER.match("/sku/**", path);
        }
        // POST 只放行搜索；/search/rebuild-index 是 GET 管理接口，不在白名单内
        return "POST".equalsIgnoreCase(method)
                && (MATCHER.match("/api/product/search/**", path) || MATCHER.match("/search/**", path));
    }
}
