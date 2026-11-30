package com.ecommerce.payment.config;

import com.ecommerce.common.security.InternalApiKeyFilter;
import com.ecommerce.common.security.InternalApiProperties;
import feign.RequestInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 支付服务调用订单服务内部接口时自动带密钥 */
@Configuration
public class InternalFeignConfig {

    @Bean
    public RequestInterceptor internalApiKeyInterceptor(InternalApiProperties properties) {
        return template -> template.header(InternalApiKeyFilter.HEADER, properties.getKey());
    }
}
