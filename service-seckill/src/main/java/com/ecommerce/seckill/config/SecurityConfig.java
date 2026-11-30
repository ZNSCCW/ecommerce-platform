package com.ecommerce.seckill.config;

import com.ecommerce.common.security.InternalApiKeyFilter;
import com.ecommerce.common.security.InternalApiProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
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
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 支付服务回写秒杀单状态，必须带内部密钥
                        .requestMatchers("/internal/**").hasRole(InternalApiKeyFilter.ROLE)
                        .requestMatchers("/api/seckill/activities/**").permitAll()
                        .requestMatchers("/api/seckill/stock/**").permitAll()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(new InternalApiKeyFilter(internalApiProperties),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new JwtAuthFilter(redisTemplate), UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
