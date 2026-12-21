package com.ecommerce.common.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link InternalApiKeyFilter} 单元测试（不加载 Spring 上下文，直接驱动 doFilter）。
 *
 * <p>覆盖：正确密钥放行并写入 ROLE_INTERNAL、缺头/错头返回 401、
 * {@code internal.api.enabled=false} 时关闭校验、非 /internal/ 路径不参与过滤。
 */
class InternalApiKeyFilterTest {

    /** 命中 isInternalPath 的内部路径 */
    private static final String INTERNAL_URI = "/internal/order/pay-by-order-no";
    /** 普通业务路径，不参与过滤 */
    private static final String NORMAL_URI = "/api/order/1";
    private static final String KEY = "k1";

    private InternalApiProperties properties;
    private InternalApiKeyFilter filter;

    @BeforeEach
    void setUp() {
        properties = new InternalApiProperties();
        properties.setKey(KEY);
        properties.setEnabled(true);
        filter = new InternalApiKeyFilter(properties);
    }

    @AfterEach
    void tearDown() {
        // 过滤器会写入 SecurityContext，线程池下必须清理，避免污染其他测试
        SecurityContextHolder.clearContext();
    }

    @Test
    void correctTokenShouldPassAndWriteInternalRole() throws Exception {
        MockHttpServletRequest request = request("POST", INTERNAL_URI);
        request.addHeader(InternalApiKeyFilter.HEADER, KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        // 放行：chain 被调用，且没有写 401
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);

        // 放行后必须写入 ROLE_INTERNAL，否则 SecurityConfig 的 hasRole("INTERNAL") 仍会 403
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).isNotNull();
        assertThat(authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList())
                .containsExactly("ROLE_INTERNAL");
    }

    @Test
    void missingTokenShouldReturn401WithChineseMessage() throws Exception {
        MockHttpServletRequest request = request("POST", INTERNAL_URI);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).contains("application/json");
        assertThat(response.getContentAsString()).contains("内部接口鉴权失败");
        // 未放行：chain 没有被调用，也没有写入 SecurityContext
        assertThat(chain.getRequest()).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void wrongTokenShouldReturn401() throws Exception {
        MockHttpServletRequest request = request("POST", INTERNAL_URI);
        request.addHeader(InternalApiKeyFilter.HEADER, "k2"); // 错误密钥
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("内部接口鉴权失败");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void disabledFilterShouldPassWithoutToken() throws Exception {
        properties.setEnabled(false); // 本地调试：关闭校验
        MockHttpServletRequest request = request("POST", INTERNAL_URI);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
        // 关闭校验后依旧写入 ROLE_INTERNAL，前端 Security 规则才能通过
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).toList())
                .containsExactly("ROLE_INTERNAL");
    }

    @Test
    void normalPathShouldNotBeFilteredAtAll() throws Exception {
        MockHttpServletRequest request = request("GET", NORMAL_URI);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        // shouldNotFilter 生效：直接放行，不带 token 也不鉴权、不写 SecurityContext
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void productInternalPathShouldBeProtectedByInternalApiKeyFilter() throws Exception {
        MockHttpServletRequest unauthReq = request("PUT", "/internal/product/sku/stock/deduct");
        MockHttpServletResponse unauthResp = new MockHttpServletResponse();
        MockFilterChain unauthChain = new MockFilterChain();

        filter.doFilter(unauthReq, unauthResp, unauthChain);

        assertThat(unauthResp.getStatus()).isEqualTo(401);
        assertThat(unauthChain.getRequest()).isNull();

        MockHttpServletRequest authReq = request("PUT", "/internal/product/sku/stock/deduct");
        authReq.addHeader(InternalApiKeyFilter.HEADER, KEY);
        MockHttpServletResponse authResp = new MockHttpServletResponse();
        MockFilterChain authChain = new MockFilterChain();

        filter.doFilter(authReq, authResp, authChain);

        assertThat(authResp.getStatus()).isEqualTo(200);
        assertThat(authChain.getRequest()).isSameAs(authReq);
    }

    private MockHttpServletRequest request(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }
}
