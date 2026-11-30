package com.ecommerce.product.config;

import com.ecommerce.common.security.InternalApiKeyFilter;
import com.ecommerce.common.security.InternalApiProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final RedisTemplate<String, Object> redisTemplate;
    private final InternalApiProperties internalApiProperties;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 内部接口：必须由 InternalApiKeyFilter 用共享密钥认证成 ROLE_INTERNAL
                        .requestMatchers("/internal/**", "/api/product/internal/**").hasRole(InternalApiKeyFilter.ROLE)
                        // 浏览类 GET 公开
                        .requestMatchers(HttpMethod.GET, "/api/product/spu/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/product/category/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/product/sku/**").permitAll()
                        // 搜索公开；写操作必须登录（管理员角色由 @PreAuthorize 约束）
                        .requestMatchers(HttpMethod.POST, "/api/product/search/**").permitAll()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(new InternalApiKeyFilter(internalApiProperties),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new JwtAuthFilter(redisTemplate),
                        UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
