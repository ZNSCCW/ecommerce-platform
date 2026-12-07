package com.ecommerce.user.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.JwtUtil;
import com.ecommerce.common.ResultCode;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AuthService} 单元测试：验证 refreshToken 非法拦截、禁用用户拦截与轮换拉黑。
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
    void refreshTokenShouldRotateOldTokenAndIssueNewPair() {
        String refreshToken = JwtUtil.generateRefreshToken(7L);
        User active = new User();
        active.setId(7L);
        active.setUsername("alice");
        active.setStatus(1);
        Role userRole = new Role();
        userRole.setCode("USER");

        when(redisTemplate.hasKey("token:blacklist:" + refreshToken)).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(userMapper.selectById(7L)).thenReturn(active);
        when(roleMapper.findByUserId(7L)).thenReturn(List.of(userRole));

        LoginResponse resp = authService.refreshToken(refreshToken);

        assertThat(resp.getUserId()).isEqualTo(7L);
        assertThat(resp.getAccessToken()).isNotBlank();
        assertThat(resp.getRefreshToken()).isNotBlank();
        // 旧 refreshToken 必须进入黑名单，防止重放
        verify(valueOperations).set(eq("token:blacklist:" + refreshToken), eq("1"), anyLong(), eq(TimeUnit.MILLISECONDS));
    }
}
