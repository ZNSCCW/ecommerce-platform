package com.ecommerce.common.security;

import com.ecommerce.common.JwtUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link BaseJwtAuthFilter} 单元测试：验证 access token 放行、refresh token 拦截、黑名单拒绝。
 */
@ExtendWith(MockitoExtension.class)
class BaseJwtAuthFilterTest {

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private FilterChain filterChain;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private BaseJwtAuthFilter newFilter() {
        return new BaseJwtAuthFilter(redisTemplate) {
            @Override
            protected boolean isPublicRequest(HttpServletRequest request) {
                return false;
            }
        };
    }

    @Test
    void shouldAllowValidAccessTokenAndPopulateSecurityContext() throws Exception {
        String token = JwtUtil.generateAccessToken(42L, "ADMIN");
        when(redisTemplate.hasKey(BaseJwtAuthFilter.BLACKLIST_PREFIX + token)).thenReturn(false);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/order/1");
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        newFilter().doFilter(req, resp, filterChain);

        verify(filterChain).doFilter(req, resp);
        assertEquals(42L, req.getAttribute(BaseJwtAuthFilter.ATTR_USER_ID));
        assertEquals("ADMIN", req.getAttribute(BaseJwtAuthFilter.ATTR_ROLE));
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertTrue(auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority())));
    }

    @Test
    void shouldRejectRefreshTokenUsedAsAccessToken() throws Exception {
        String refreshToken = JwtUtil.generateRefreshToken(42L);
        when(redisTemplate.hasKey(BaseJwtAuthFilter.BLACKLIST_PREFIX + refreshToken)).thenReturn(false);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/order/1");
        req.addHeader("Authorization", "Bearer " + refreshToken);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        newFilter().doFilter(req, resp, filterChain);

        verify(filterChain, never()).doFilter(req, resp);
        assertEquals(401, resp.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void shouldRejectBlacklistedToken() throws Exception {
        String token = JwtUtil.generateAccessToken(42L, "USER");
        when(redisTemplate.hasKey(BaseJwtAuthFilter.BLACKLIST_PREFIX + token)).thenReturn(true);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/order/1");
        req.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        newFilter().doFilter(req, resp, filterChain);

        verify(filterChain, never()).doFilter(req, resp);
        assertEquals(401, resp.getStatus());
    }
}
