package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.EngagementNudgeNotification;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.EngagementNudgeCampaign;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.repository.BudgetRepository;
import com.moniewise.moniewise_backend.repository.EngagementNudgeNotificationRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WelcomeGiftServiceTest {

    private final UserRepository users = mock(UserRepository.class);
    private final BudgetRepository budgets = mock(BudgetRepository.class);
    private final SystemConfigService config = mock(SystemConfigService.class);
    private final EngagementNudgeNotificationRepository sent = mock(EngagementNudgeNotificationRepository.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AuthSessionService sessions = mock(AuthSessionService.class);
    private final WelcomeGiftService service = new WelcomeGiftService(
            users, budgets, config, sent, notifications, sessions, mock(PlatformTransactionManager.class));

    private final LocalDateTime now = LocalDateTime.of(2026, 12, 10, 10, 30);

    @BeforeEach
    void setUp() {
        when(config.getBigDecimal(eq(SystemConfigService.BUDGET_CREATION_FEE), any())).thenReturn(new BigDecimal("200"));
        when(config.getString(eq(WelcomeGiftService.IMAGE_CONFIG_KEY), any())).thenAnswer(i -> i.getArgument(1));
        when(sessions.getActivePushTargets(anyLong()))
                .thenReturn(List.of(new AuthSessionService.PushTarget("t", "ANDROID")));
    }

    private User joined(long daysAgo) {
        User u = new User();
        u.setId(5L);
        u.setCreatedAt(now.minusDays(daysAgo).minusHours(1));
        Map<String, Object> profile = new HashMap<>();
        profile.put("name", "ADA OBI");
        u.setProfileData(profile);
        return u;
    }

    @Test
    void aNewCustomerWithNoBudgetHasTheGift() {
        WelcomeGiftService.Offer offer = service.offerFor(joined(2), now).orElseThrow();
        assertEquals(new BigDecimal("200"), offer.amount());
        assertEquals("/images/welcome-gift.jpg", offer.imageUrl());
    }

    @Test
    void noGiftAfter30Days() {
        assertTrue(service.offerFor(joined(30), now).isEmpty());
    }

    @Test
    void noGiftOnceTheyHaveABudget() {
        when(budgets.countByUserId(5L)).thenReturn(1L);
        assertTrue(service.offerFor(joined(2), now).isEmpty());
    }

    @Test
    void noGiftWhenTheSetupFeeIsZero() {
        when(config.getBigDecimal(eq(SystemConfigService.BUDGET_CREATION_FEE), any())).thenReturn(BigDecimal.ZERO);
        assertTrue(service.offerFor(joined(2), now).isEmpty());
    }

    @Test
    void pushDaysAreOneThreeSevenFourteenTwentyFive() {
        assertEquals(-1, WelcomeGiftService.dueStep(0));
        assertEquals(0, WelcomeGiftService.dueStep(1));
        assertEquals(0, WelcomeGiftService.dueStep(2));
        assertEquals(1, WelcomeGiftService.dueStep(3));
        assertEquals(2, WelcomeGiftService.dueStep(7));
        assertEquals(3, WelcomeGiftService.dueStep(14));
        assertEquals(4, WelcomeGiftService.dueStep(29));
    }

    @Test
    void dayOneSendsTheCongratulationsPushToBudgetSetup() {
        assertTrue(service.sendDuePush(joined(1), now));

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notifications).enqueuePushOnlyNotification(eq(5L), eq(NotificationType.WELCOME_GIFT),
                title.capture(), body.capture(), eq("/create_budget"), anyLong());
        assertEquals("Congratulations, Ada! 🎁", title.getValue());
        assertEquals("You have a free gift from Wisemonie. Tap to claim it.", body.getValue());
        ArgumentCaptor<EngagementNudgeNotification> row = ArgumentCaptor.forClass(EngagementNudgeNotification.class);
        verify(sent).save(row.capture());
        assertEquals(EngagementNudgeCampaign.WELCOME_GIFT, row.getValue().getCampaign());
        assertEquals("STEP_1", row.getValue().getOccasionKey());
    }

    @Test
    void theSameStepIsNeverSentTwice() {
        when(sent.existsByUserIdAndCampaignAndOccasionKey(5L, EngagementNudgeCampaign.WELCOME_GIFT, "STEP_1"))
                .thenReturn(true);
        assertFalse(service.sendDuePush(joined(2), now));
        verifyNoInteractions(notifications);
    }

    @Test
    void someoneWhoJoinedBeforeLaunchGetsOnlyTheLatestStepNotABacklog() {
        assertTrue(service.sendDuePush(joined(15), now));
        ArgumentCaptor<EngagementNudgeNotification> row = ArgumentCaptor.forClass(EngagementNudgeNotification.class);
        verify(sent).save(row.capture());
        assertEquals("STEP_4", row.getValue().getOccasionKey());
    }

    @Test
    void anEarlierStepIsNotSentAfterALaterOne() {
        when(sent.existsByUserIdAndCampaignAndOccasionKey(5L, EngagementNudgeCampaign.WELCOME_GIFT, "STEP_4"))
                .thenReturn(true);
        assertFalse(service.sendDuePush(joined(15), now));
    }

    @Test
    void theLastPushCountsTheDaysLeft() {
        service.sendDuePush(joined(25), now);
        verify(notifications).enqueuePushOnlyNotification(eq(5L), eq(NotificationType.WELCOME_GIFT),
                eq("Your gift expires in 5 days"), eq("Claim your free gift before it's gone."), any(), anyLong());
    }

    @Test
    void nothingIsRecordedWhenThePhoneCannotGetPushes() {
        when(sessions.getActivePushTargets(5L)).thenReturn(List.of());
        assertFalse(service.sendDuePush(joined(1), now));
        verify(sent, never()).save(any());
    }

    @Test
    void noPushOnceTheyHaveABudget() {
        when(budgets.countByUserId(5L)).thenReturn(1L);
        assertFalse(service.sendDuePush(joined(3), now));
        verifyNoInteractions(notifications);
    }

    @Test
    void theFirstBudgetSaysGiftClaimedWithTheFeeItCovered() {
        service.onFirstBudgetCreated(5L, 60);
        verify(notifications).sendTitledNotification("5", "Gift claimed! 🎉",
                "Your ₦400 gift covered the setup fee on your first budget.",
                NotificationType.WELCOME_GIFT_CLAIMED, null, "/budget");
    }

    @Test
    void noGiftClaimedMessageWhenThereWasNoFee() {
        when(config.getBigDecimal(eq(SystemConfigService.BUDGET_CREATION_FEE), any())).thenReturn(BigDecimal.ZERO);
        service.onFirstBudgetCreated(5L, 30);
        verifyNoInteractions(notifications);
    }

    @Test
    void namelessCustomersGetPlainCopy() {
        assertEquals("Congratulations! 🎁", WelcomeGiftService.copy(0, null, 29)[0]);
        assertEquals("You haven't claimed your gift yet", WelcomeGiftService.copy(2, null, 20)[0]);
    }
}
