package com.ecommerce.order.config;

import com.ecommerce.common.security.InternalApiKeyFilter;
import com.ecommerce.common.security.InternalApiProperties;
import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 让订单服务发起的所有 Feign 调用自动带上内部接口密钥。
 * 没有这个头，商品服务的 /internal/** 会直接 401。
 */
@Configuration
public class InternalFeignConfig {

    @Bean
    public RequestInterceptor internalApiKeyInterceptor(InternalApiProperties properties) {
        return template -> template.header(InternalApiKeyFilter.HEADER, properties.getKey());
    }
}
