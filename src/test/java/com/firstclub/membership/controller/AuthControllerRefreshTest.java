package com.firstclub.membership.controller;

import com.firstclub.membership.dto.TokenRefreshRequestDTO;
import com.firstclub.membership.exception.MembershipException;
import com.firstclub.membership.security.JwtTokenProvider;
import com.firstclub.membership.service.TokenBlacklistService;
import com.firstclub.membership.service.UserService;
import com.firstclub.platform.ratelimit.RateLimitService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AuthControllerRefreshTest {

    private JwtTokenProvider jwtTokenProvider;
    private TokenBlacklistService tokenBlacklistService;
    private UserDetailsService userDetailsService;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        jwtTokenProvider = mock(JwtTokenProvider.class);
        tokenBlacklistService = mock(TokenBlacklistService.class);
        userDetailsService = mock(UserDetailsService.class);
        controller = new AuthController(
                mock(AuthenticationManager.class),
                jwtTokenProvider,
                mock(UserService.class),
                userDetailsService,
                tokenBlacklistService,
                mock(RateLimitService.class));
    }

    @Test
    void refreshRotatesRefreshTokenAndRevokesThePreviousOne() {
        when(jwtTokenProvider.validateRefreshToken("old-refresh")).thenReturn(true);
        when(jwtTokenProvider.getUsernameFromToken("old-refresh")).thenReturn("user@example.test");
        when(tokenBlacklistService.isBlacklisted("old-refresh")).thenReturn(false);
        when(userDetailsService.loadUserByUsername("user@example.test"))
                .thenReturn(User.withUsername("user@example.test")
                        .password("encoded").roles("USER").build());
        when(jwtTokenProvider.generateToken(any())).thenReturn("new-access");
        when(jwtTokenProvider.generateRefreshToken(any())).thenReturn("new-refresh");

        var response = controller.refresh(request("old-refresh"));

        assertThat(response.getBody().getToken()).isEqualTo("new-access");
        assertThat(response.getBody().getRefreshToken()).isEqualTo("new-refresh");
        verify(tokenBlacklistService).blacklist("old-refresh");
    }

    @Test
    void refreshRejectsAccessTokensBeforeLoadingTheUser() {
        when(jwtTokenProvider.validateRefreshToken("access-token")).thenReturn(false);

        assertThatThrownBy(() -> controller.refresh(request("access-token")))
                .isInstanceOf(MembershipException.class);

        verifyNoInteractions(userDetailsService);
        verify(tokenBlacklistService, never()).blacklist(anyString());
    }

    private static TokenRefreshRequestDTO request(String token) {
        TokenRefreshRequestDTO request = new TokenRefreshRequestDTO();
        request.setRefreshToken(token);
        return request;
    }
}
