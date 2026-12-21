package com.ecommerce.user.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.JwtUtil;
import com.ecommerce.common.ResultCode;
import com.ecommerce.user.dto.LoginRequest;
import com.ecommerce.user.dto.LoginResponse;
import com.ecommerce.user.entity.Role;
import com.ecommerce.user.entity.User;
import com.ecommerce.user.mapper.PermissionMapper;
import com.ecommerce.user.mapper.RoleMapper;
import com.ecommerce.user.mapper.UserMapper;
import com.ecommerce.user.mapper.UserRoleMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AuthService} 单元测试：验证 refreshToken 非法拦截、禁用用户拦截、
 * 同秒轮换不自拉黑（随机 jti）、SET NX PX 防并发重放、登出 trim 与角色优先级确定性。
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserMapper userMapper;
    @Mock
    private RoleMapper roleMapper;
    @Mock
    private PermissionMapper permissionMapper;
    @Mock
    private UserRoleMapper userRoleMapper;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ValueOperations<String, Object> valueOperations;

    @InjectMocks
    private AuthService authService;

    @Test
    void refreshTokenShouldThrow401OnMalformedToken() {
        when(redisTemplate.hasKey("token:blacklist:bad.token")).thenReturn(false);

        assertThatThrownBy(() -> authService.refreshToken("bad.token"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.TOKEN_INVALID.getCode()));

        verifyNoInteractions(userMapper);
    }

    @Test
    void refreshTokenShouldRejectAccessToken() {
        String accessToken = JwtUtil.generateAccessToken(1L, "USER");
        when(redisTemplate.hasKey("token:blacklist:" + accessToken)).thenReturn(false);

        assertThatThrownBy(() -> authService.refreshToken(accessToken))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.TOKEN_INVALID.getCode()));

        verifyNoInteractions(userMapper);
    }

    @Test
    void refreshTokenShouldRejectDisabledUser() {
        String refreshToken = JwtUtil.generateRefreshToken(7L);
        User disabled = new User();
        disabled.setId(7L);
        disabled.setStatus(0);

        when(redisTemplate.hasKey("token:blacklist:" + refreshToken)).thenReturn(false);
        when(userMapper.selectById(7L)).thenReturn(disabled);

        assertThatThrownBy(() -> authService.refreshToken(refreshToken))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.USER_DISABLED.getCode()));
    }

    @Test
    void refreshTokenShouldRotateOldTokenAtomicallyAndIssueDistinctNewTokenInSameSecond() {
        String refreshToken = JwtUtil.generateRefreshToken(7L);
        User active = new User();
        active.setId(7L);
        active.setUsername("alice");
        active.setStatus(1);
        Role userRole = new Role();
        userRole.setCode("USER");

        when(redisTemplate.hasKey("token:blacklist:" + refreshToken)).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("token:blacklist:" + refreshToken), eq("1"),
                anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);
        when(userMapper.selectById(7L)).thenReturn(active);
        when(roleMapper.findByUserId(7L)).thenReturn(List.of(userRole));

        LoginResponse resp = authService.refreshToken(refreshToken);

        assertThat(resp.getUserId()).isEqualTo(7L);
        assertThat(resp.getAccessToken()).isNotBlank();
        assertThat(resp.getRefreshToken()).isNotBlank().isNotEqualTo(refreshToken);
        // 原子消费旧 refreshToken（SET NX PX），防止并发重放
        verify(valueOperations).setIfAbsent(eq("token:blacklist:" + refreshToken), eq("1"),
                anyLong(), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void refreshTokenShouldRejectConcurrentReplayWhenSetIfAbsentReturnsFalse() {
        String refreshToken = JwtUtil.generateRefreshToken(7L);
        User active = new User();
        active.setId(7L);
        active.setUsername("alice");
        active.setStatus(1);

        when(redisTemplate.hasKey("token:blacklist:" + refreshToken)).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("token:blacklist:" + refreshToken), eq("1"),
                anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(false);
        when(userMapper.selectById(7L)).thenReturn(active);

        assertThatThrownBy(() -> authService.refreshToken(refreshToken))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.TOKEN_INVALID.getCode()));

        verifyNoInteractions(roleMapper);
    }

    @Test
    void loginShouldSelectAdminPrimaryRoleDeterministicallyWhenUserHasMultipleRoles() {
        User admin = new User();
        admin.setId(1L);
        admin.setUsername("admin");
        admin.setPassword("encoded");
        admin.setStatus(1);

        Role userRole = new Role();
        userRole.setCode("USER");
        Role adminRole = new Role();
        adminRole.setCode("ADMIN");

        LoginRequest req = new LoginRequest();
        req.setUsername("admin");
        req.setPassword("admin123");

        when(userMapper.selectOne(any())).thenReturn(admin);
        when(passwordEncoder.matches("admin123", "encoded")).thenReturn(true);
        // 即使 DB 返回 [USER, ADMIN]，主角色也必须稳定选出 ADMIN
        when(roleMapper.findByUserId(1L)).thenReturn(List.of(userRole, adminRole));

        LoginResponse resp = authService.login(req);

        assertThat(JwtUtil.parseToken(resp.getAccessToken()).get("role", String.class)).isEqualTo("ADMIN");
    }

    @Test
    void logoutShouldTrimWhitespaceBeforeWritingBlacklist() {
        String accessToken = JwtUtil.generateAccessToken(9L, "USER");
        String refreshToken = JwtUtil.generateRefreshToken(9L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        authService.logout("  " + accessToken + "  ", " " + refreshToken + "\n");

        verify(valueOperations).set(eq("token:blacklist:" + accessToken), eq("1"), anyLong(), eq(TimeUnit.MILLISECONDS));
        verify(valueOperations).set(eq("token:blacklist:" + refreshToken), eq("1"), anyLong(), eq(TimeUnit.MILLISECONDS));
    }
}
