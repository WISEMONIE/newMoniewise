package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.BvnStateDto;
import com.moniewise.moniewise_backend.entity.BvnServiceWaiting;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.exception.BvnProviderUnavailableException;
import com.moniewise.moniewise_backend.repository.BvnServiceWaitingRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** How often the BVN service is tried, and when a message may be promised. */
class BvnWaitingServiceTest {

    private final BvnServiceWaitingRepository rows = mock(BvnServiceWaitingRepository.class);
    private final BvnConfirmationService bvn = mock(BvnConfirmationService.class);
    private final WalletOpeningService wallets = mock(WalletOpeningService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final List<BvnServiceWaiting> waiting = new ArrayList<>();
    private Instant now = Instant.parse("2026-12-18T09:00:00Z");
    private BvnWaitingService service;

    @BeforeEach
    void setUp() {
        service = new BvnWaitingService(rows, bvn, wallets, users, notifications,
                mock(PlatformTransactionManager.class));
        service.setClock(new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("Africa/Lagos"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        });
        User ada = new User();
        ada.setEmail("ada@example.test");
        when(users.findById(anyLong())).thenReturn(Optional.of(ada));
        when(bvn.state(anyLong())).thenReturn(BvnStateDto.of(BvnStateDto.State.NONE));
        when(rows.findFirstByToldAtIsNullOrderByTriedAtAsc()).thenAnswer(i -> waiting.stream().findFirst());
        when(rows.findTop100ByToldAtIsNullOrderByCreatedAtAsc()).thenAnswer(i -> List.copyOf(waiting));
        when(rows.claim(anyLong(), any())).thenAnswer(i -> {
            waiting.removeIf(w -> w.getUserId().equals(i.getArgument(0)));
            return 1;
        });
        when(rows.save(anyLong(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            BvnServiceWaiting w = new BvnServiceWaiting();
            w.setUserId(i.getArgument(0));
            w.setBvn(i.getArgument(1));
            waiting.add(w);
            return 1;
        });
        when(notifications.sendTitledNotification(any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(notifications.sendBvnServiceBackEmail(any(), any())).thenReturn(true);
    }

    private BvnProviderUnavailableException hitsOutage(long userId) {
        return assertThrows(BvnProviderUnavailableException.class, () -> service.remembering(
                userId, "22222222222", "Ada", "Obi", "1995-04-12", () -> {
                    throw new BvnProviderUnavailableException("down");
                }));
    }

    private void tries(int times) {
        verify(bvn, times(times)).check(anyLong(), any(), any(), any(), any());
    }

    @Test
    void nobodyWaitingMeansNoPaidChecksAtAll() {
        for (int i = 0; i < 100; i++) {
            service.run();
            now = now.plus(Duration.ofMinutes(1));
        }
        tries(0);
    }

    @Test
    void triesAfterFiveMinutesThenSlowsDownToOnceAnHour() {
        doThrow(new BvnProviderUnavailableException("down")).when(bvn).check(anyLong(), any(), any(), any(), any());
        assertTrue(hitsOutage(1).isWillTell());
        List<Long> at = new ArrayList<>();
        int before = 0;
        for (long minute = 0; minute <= 260; minute++) {
            service.run();
            int count = (int) mockingDetails(bvn).getInvocations().stream()
                    .filter(c -> c.getMethod().getName().equals("check")).count();
            if (count > before) at.add(minute);
            before = count;
            now = now.plus(Duration.ofMinutes(1));
        }
        assertEquals(List.of(5L, 15L, 35L, 75L, 135L, 195L, 255L), at);
        verify(notifications, never()).sendTitledNotification(any(), any(), any(), any(), any(), any());
    }

    @Test
    void oneGoodCheckTellsEveryoneWaiting() {
        hitsOutage(1);
        hitsOutage(2);
        hitsOutage(3);
        now = now.plus(Duration.ofMinutes(5));
        service.run();
        tries(1);
        verify(notifications, times(3)).sendTitledNotification(any(), any(), any(), any(), any(), any());
        verify(notifications, times(3)).sendBvnServiceBackEmail(anyString(), anyString());
        service.run();
        tries(1);
    }

    @Test
    void someoneElseGettingThroughMeansTryingAtOnce() {
        hitsOutage(1);
        assertEquals("ok", service.remembering(2L, "2", null, null, null, () -> "ok"));
        service.run();
        tries(1);
    }

    @Test
    void ourOwnRefusalSaysNothingAboutTheService() {
        hitsOutage(1);
        hitsOutage(2);
        doThrow(new IllegalArgumentException("This BVN is already linked to another account."))
                .when(bvn).check(eq(1L), any(), any(), any(), any());
        doThrow(new BvnProviderUnavailableException("down")).when(bvn).check(eq(2L), any(), any(), any(), any());
        now = now.plus(Duration.ofMinutes(5));
        service.run();
        verify(notifications).sendTitledNotification(eq("1"), any(), any(), any(), any(), any());
        verify(notifications, never()).sendTitledNotification(eq("2"), any(), any(), any(), any(), any());
    }

    @Test
    void noPromiseWhenTheWaitCouldNotBeSaved() {
        when(rows.save(anyLong(), any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("no database"));
        assertFalse(hitsOutage(1).isWillTell());
    }

    @Test
    void aWrongBvnIsNotAnOutage() {
        assertThrows(IllegalArgumentException.class, () -> service.remembering(1L, "2", null, null, null, () -> {
            throw new IllegalArgumentException(SecureWavePaymentProvider.BVN_NOT_FOUND_MESSAGE);
        }));
        verify(rows, never()).save(anyLong(), any(), any(), any(), any(), any());
    }

    @Test
    void aFailedEmailIsTriedAgainThenStopped() {
        BvnServiceWaiting told = new BvnServiceWaiting();
        told.setUserId(1L);
        when(rows.findTop100ByToldAtIsNotNullOrderByToldAtAsc()).thenReturn(List.of(told));
        when(notifications.sendBvnServiceBackEmail(any(), any())).thenReturn(false);
        service.run();
        verify(rows).emailFailed(1L);
        verify(rows, never()).finish(anyLong());
        told.setEmailTries(BvnWaitingService.EMAIL_TRIES);
        service.run();
        verify(rows).finish(1L);
        verify(notifications, times(1)).sendBvnServiceBackEmail(any(), any());
    }
}
