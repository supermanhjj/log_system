package com.nari.ruilog.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.nari.ruilog.auth.repo.AuthRepository;
import com.nari.ruilog.auth.repo.AuthRepository.UserRow;
import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.PasswordService;
import com.nari.ruilog.common.web.BizException;

class AuthServiceTest {

    private static final JwtService JWT =
            new JwtService("unit-test-secret-please-change", "HS256", 60, false);

    private static UserRow user(long tokenVersion) {
        return new UserRow(7L, "alice", "Alice", "viewer", "只读用户", "$2a$hash", true,
                "i6000", "I6000", OffsetDateTime.now(), "", tokenVersion);
    }

    private static String token(long userId, long version) {
        Map<String, Object> u = Map.of(
                "id", userId, "account", "alice", "name", "Alice",
                "role_key", "viewer", "tenant_code", "i6000", "token_version", version);
        return String.valueOf(JWT.createToken(u).get("token"));
    }

    @Test
    void logoutBumpsTokenVersion() {
        AuthRepository repo = mock(AuthRepository.class);
        PasswordService passwords = mock(PasswordService.class);
        when(repo.findById(7L)).thenReturn(user(2L));
        AuthService service = new AuthService(repo, passwords, JWT, new LoginAttemptGuard());

        service.logout("Bearer " + token(7L, 2L), "10.0.0.1");

        verify(repo).bumpTokenVersion(7L);
    }

    @Test
    void currentUserRejectsStaleTokenVersion() {
        AuthRepository repo = mock(AuthRepository.class);
        PasswordService passwords = mock(PasswordService.class);
        when(repo.findById(7L)).thenReturn(user(3L));
        AuthService service = new AuthService(repo, passwords, JWT, new LoginAttemptGuard());

        assertThatThrownBy(() -> service.currentUser("Bearer " + token(7L, 2L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("登录态已失效");
    }

    @Test
    void loginKeepsTokenVersionAndClearsFailureState() {
        AuthRepository repo = mock(AuthRepository.class);
        PasswordService passwords = mock(PasswordService.class);
        UserRow active = user(5L);
        when(repo.loginSecurityParams(any())).thenReturn(List.of());
        when(repo.findByAccount("alice")).thenReturn(active);
        when(passwords.matches("secret123", active.passwordHash())).thenReturn(true);
        when(repo.selectLastLogin(7L)).thenReturn(OffsetDateTime.now());
        when(repo.permissionsForRole("viewer")).thenReturn(List.of("search:view"));
        AuthService service = new AuthService(repo, passwords, JWT, new LoginAttemptGuard());

        Map<String, Object> body = service.login(
                new AuthService.LoginRequest("Alice", "secret123", "i6000", false), "10.0.0.1");

        assertThat(JWT.parse(String.valueOf(body.get("token")))).containsEntry("ver", 5);
        verify(repo).touchLastLogin(7L, "10.0.0.1");
    }

    @Test
    void repeatedLoginFailuresAreThrottled() {
        AuthRepository repo = mock(AuthRepository.class);
        PasswordService passwords = mock(PasswordService.class);
        when(repo.loginSecurityParams(any())).thenReturn(List.of());
        when(repo.findByAccount("ghost")).thenReturn(null);
        AuthService service = new AuthService(repo, passwords, JWT, new LoginAttemptGuard());

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> service.login(
                    new AuthService.LoginRequest("ghost", "wrong-password", "", false), "10.0.0.9"))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getStatus()).isEqualTo(401);
        }
        assertThatThrownBy(() -> service.login(
                new AuthService.LoginRequest("ghost", "wrong-password", "", false), "10.0.0.9"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getStatus()).isEqualTo(429);
        assertThatThrownBy(() -> service.login(
                new AuthService.LoginRequest("ghost", "wrong-password", "", false), "10.0.0.9"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getStatus()).isEqualTo(429);
        verify(passwords, atLeastOnce()).verifyDummy("wrong-password");
        verify(repo, times(5)).insertAudit(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}