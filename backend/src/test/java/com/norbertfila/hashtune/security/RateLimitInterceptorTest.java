package com.norbertfila.hashtune.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.norbertfila.hashtune.exceptions.application.TooManyRequestsException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitInterceptorTest {
    private final RequestRateLimiter limiter = mock(RequestRateLimiter.class);
    private final AuthenticatedIdentityResolver resolver = mock(AuthenticatedIdentityResolver.class);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor(limiter, resolver);

    @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

    @Test void adminBypassesLimiter() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin", "", List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        interceptor.preHandle(new MockHttpServletRequest("GET", "/api/v1/library/tracks"), new MockHttpServletResponse(), new Object());
        verifyNoInteractions(limiter);
    }

    @Test void ordinaryUserIsStillLimited() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "user", "", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        when(resolver.resolveOptional(any())).thenReturn(Optional.empty());
        when(limiter.check(any(), anyString(), anyBoolean())).thenReturn(RateLimitDecision.reject(Duration.ofSeconds(1)));
        assertThatThrownBy(() -> interceptor.preHandle(new MockHttpServletRequest("GET", "/api/v1/library/tracks"),
                new MockHttpServletResponse(), new Object())).isInstanceOf(TooManyRequestsException.class);
    }
}
