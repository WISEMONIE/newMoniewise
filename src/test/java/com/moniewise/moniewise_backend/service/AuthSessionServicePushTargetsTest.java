package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.AuthSession;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.UserDeviceToken;
import com.moniewise.moniewise_backend.repository.AuthSessionRepository;
import com.moniewise.moniewise_backend.repository.UserDeviceTokenRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * One push per phone: the 9 Dec logs showed one customer getting the same
 * reminder about 12 times, one per token the server had kept for them.
 */
class AuthSessionServicePushTargetsTest {

    private final AuthSessionRepository sessions = mock(AuthSessionRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final UserDeviceTokenRepository tokens = mock(UserDeviceTokenRepository.class);
    private final AuthSessionService service = new AuthSessionService(sessions, users, tokens);
    private final LocalDateTime now = LocalDateTime.now();

    private static UserDeviceToken token(String value, String deviceId, String sessionId, LocalDateTime seen) {
        UserDeviceToken t = new UserDeviceToken();
        t.setFcmToken(value);
        t.setDevicePlatform("ANDROID");
        t.setDeviceId(deviceId);
        t.setSessionId(sessionId);
        t.setLastSeenAt(seen);
        return t;
    }

    private List<String> targets(UserDeviceToken... newestFirst) {
        when(tokens.findActiveByUserId(71L)).thenReturn(List.of(newestFirst));
        return service.getActivePushTargets(71L).stream().map(AuthSessionService.PushTarget::token).toList();
    }

    @Test
    void manyTokensOfOnePhoneGetOnePush() {
        List<UserDeviceToken> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(token("t" + i, "phone-a", "s" + i, now.minusHours(i)));
        }
        assertEquals(List.of("t0"), targets(all.toArray(UserDeviceToken[]::new)));
    }

    @Test
    void tokensOfOneSignInWithoutDeviceIdGetOnePush() {
        assertEquals(List.of("new"), targets(
                token("new", null, "s1", now),
                token("old", null, "s1", now.minusDays(1))));
    }

    @Test
    void twoPhonesBothGetIt() {
        assertEquals(List.of("a", "b"), targets(
                token("a", "phone-a", "s1", now),
                token("b", "phone-b", "s2", now.minusDays(2))));
    }

    @Test
    void atMostThreePhones() {
        assertEquals(List.of("a", "b", "c"), targets(
                token("a", "pa", null, now),
                token("b", "pb", null, now.minusHours(1)),
                token("c", "pc", null, now.minusHours(2)),
                token("d", "pd", null, now.minusHours(3)),
                token("e", "pe", null, now.minusHours(4))));
    }

    @Test
    void aPhoneUnseenFor30DaysIsSkippedWhenThereIsANewerOne() {
        assertEquals(List.of("fresh"), targets(
                token("fresh", "pa", null, now),
                token("stale", "pb", null, now.minusDays(45))));
    }

    @Test
    void aCustomerWhoStoppedOpeningTheAppIsStillReached() {
        assertEquals(List.of("only"), targets(token("only", "pa", null, now.minusDays(90))));
    }

    @Test
    void sessionAndOldUserTokensAreNotAddedNextToDeviceTokens() {
        AuthSession s = new AuthSession();
        s.setFcmToken("session-token");
        when(sessions.findActivePushSessionsByUserId(71L)).thenReturn(List.of(s));
        when(users.findFcmTokenById(71L)).thenReturn("legacy-token");

        assertEquals(List.of("device-token"), targets(token("device-token", "pa", null, now)));
    }

    @Test
    void withNoDeviceTokenTheSessionTokenIsUsed() {
        AuthSession s = new AuthSession();
        s.setFcmToken("session-token");
        when(sessions.findActivePushSessionsByUserId(71L)).thenReturn(List.of(s));
        when(users.findFcmTokenById(71L)).thenReturn("legacy-token");

        assertEquals(List.of("session-token"), targets());
    }

    @Test
    void withNothingElseTheOldUserTokenIsUsed() {
        when(sessions.findActivePushSessionsByUserId(71L)).thenReturn(List.of());
        when(users.findFcmTokenById(71L)).thenReturn("legacy-token");

        assertEquals(List.of("legacy-token"), targets());
    }

    @Test
    void aNewTokenSwitchesOffThePhonesOldTokens() {
        User user = new User();
        user.setId(71L);
        user.setEmail("ada@example.test");
        AuthSession session = new AuthSession();
        session.setUser(user);
        session.setSessionId("s1");
        when(sessions.findByUserEmailAndSessionIdAndRevokedFalse("ada@example.test", "s1"))
                .thenReturn(Optional.of(session));
        when(tokens.findByFcmToken("new-token")).thenReturn(Optional.empty());

        service.attachFcmToken("ada@example.test", "s1", "new-token", "android", "phone-a");

        verify(tokens).deactivateOtherTokensOnDevice(eq("phone-a"), eq("new-token"), any(), eq("REPLACED_ON_DEVICE"));
        verify(tokens).deactivateOtherTokensInSession(eq(71L), eq("s1"), eq("new-token"), any(), eq("REPLACED_ON_DEVICE"));
    }

    @Test
    void withoutADeviceIdOnlyTheSameSignInIsTouched() {
        User user = new User();
        user.setId(71L);
        user.setEmail("ada@example.test");
        AuthSession session = new AuthSession();
        session.setUser(user);
        session.setSessionId("s1");
        when(sessions.findByUserEmailAndSessionIdAndRevokedFalse("ada@example.test", "s1"))
                .thenReturn(Optional.of(session));
        when(tokens.findByFcmToken("new-token")).thenReturn(Optional.empty());

        service.attachFcmToken("ada@example.test", "s1", "new-token", "android", "  ");

        verify(tokens, never()).deactivateOtherTokensOnDevice(anyString(), anyString(), any(), anyString());
        verify(tokens).deactivateOtherTokensInSession(anyLong(), eq("s1"), eq("new-token"), any(), anyString());
    }
}
