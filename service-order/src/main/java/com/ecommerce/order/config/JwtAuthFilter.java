package com.ecommerce.order.config;

import com.ecommerce.common.security.BaseJwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * 订单服务鉴权：没有匿名业务接口。
 * 支付服务回调走 /internal/order/**，由 InternalApiKeyFilter 用共享密钥鉴权。
 */
public class JwtAuthFilter extends BaseJwtAuthFilter {

    public JwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        super(redisTemplate);
    }

    @Override
    protected boolean isPublicRequest(HttpServletRequest request) {
        return false;
    }
}
