package com.ecommerce.user.controller;

import com.ecommerce.user.dto.RefreshTokenRequest;
import com.ecommerce.user.service.AuthService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AuthControllerTest {

    @Mock
    private AuthService authService;

    @InjectMocks
    private AuthController authController;

    @Test
    void logoutShouldTrimBearerAccessTokenAndRefreshToken() {
        RefreshTokenRequest req = new RefreshTokenRequest();
        req.setRefreshToken("  refresh.jwt.token  ");

        authController.logout("  Bearer   access.jwt.token  ", req);

        verify(authService).logout("access.jwt.token", "refresh.jwt.token");
    }
}
