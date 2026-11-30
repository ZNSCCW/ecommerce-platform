package com.ecommerce.seckill.config;

import com.ecommerce.common.security.InternalApiKeyFilter;
import com.ecommerce.common.security.InternalApiProperties;
import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 秒杀服务调用商品服务内部接口（扣真实库存）时自动带密钥 */
@Configuration
public class InternalFeignConfig {

    @Bean
    public RequestInterceptor internalApiKeyInterceptor(InternalApiProperties properties) {
        return template -> template.header(InternalApiKeyFilter.HEADER, properties.getKey());
    }
}
