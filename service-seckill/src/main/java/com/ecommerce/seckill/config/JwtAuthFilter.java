package com.ecommerce.seckill.config;

import com.ecommerce.common.security.BaseJwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.util.AntPathMatcher;

/** 秒杀服务鉴权：活动与实时库存匿名可看，下单/预热必须登录 */
public class JwtAuthFilter extends BaseJwtAuthFilter {

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    public JwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        super(redisTemplate);
    }

    @Override
    protected boolean isPublicRequest(HttpServletRequest request) {
        String path = request.getRequestURI();
        return MATCHER.match("/api/seckill/activities/**", path)
                || MATCHER.match("/api/seckill/stock/**", path);
    }
}
