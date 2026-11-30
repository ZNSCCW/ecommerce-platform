package com.ecommerce.user.config;

import com.ecommerce.common.security.BaseJwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.RedisTemplate;

/** 用户服务鉴权：只放行注册/登录/刷新 */
public class JwtAuthFilter extends BaseJwtAuthFilter {

    private static final String[] WHITE_LIST = {
            "/api/user/login",
            "/api/user/register",
            "/api/user/refresh"
    };

    public JwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        super(redisTemplate);
    }

    @Override
    protected boolean isPublicRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        for (String white : WHITE_LIST) {
            if (path.equals(white)) {
                return true;
            }
        }
        return false;
    }
}
