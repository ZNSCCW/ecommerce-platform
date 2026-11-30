package com.ecommerce.common.security;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 服务间内部接口的鉴权配置。
 *
 * <p>内部接口（路径含 {@code /internal/}）不对公网开放，调用方必须携带
 * {@code X-Internal-Token} 头。密钥通过环境变量 {@code INTERNAL_API_KEY} 注入，
 * 未注入时使用开发默认值——生产环境必须覆盖，否则等同于没有鉴权。
 *
 * <p>{@code internal.api.enabled=false} 只用于本地调试，默认开启。
 */
@Data
@Component
@ConfigurationProperties(prefix = "internal.api")
public class InternalApiProperties {

    /** 是否校验内部接口密钥；关闭后内部接口对任何调用方开放，仅限本地调试 */
    private boolean enabled = true;

    /** 服务间共享密钥，所有服务必须一致 */
    private String key = System.getenv().getOrDefault("INTERNAL_API_KEY", "dev-internal-key-change-me");
}
