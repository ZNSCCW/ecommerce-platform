package com.ecommerce.payment.config;

import com.ecommerce.common.security.BaseJwtAuthFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.RedisTemplate;

/** 支付服务鉴权：只有支付宝异步回调匿名可达（它靠验签防伪造） */
public class JwtAuthFilter extends BaseJwtAuthFilter {

    public JwtAuthFilter(RedisTemplate<String, Object> redisTemplate) {
        super(redisTemplate);
    }

    @Override
    protected boolean isPublicRequest(HttpServletRequest request) {
        // 精确匹配，禁止 substring，防止 /api/payment/notifyXxx 被误放行
        return "/api/payment/notify".equals(request.getRequestURI());
    }
}
