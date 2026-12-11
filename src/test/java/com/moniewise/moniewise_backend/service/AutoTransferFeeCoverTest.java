package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.WithdrawalQuoteResponse;
import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.EnvelopeAutoTransfer;
import com.moniewise.moniewise_backend.entity.FeeReserve;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.psp.PaymentGateway;
import com.moniewise.moniewise_backend.psp.PaymentGatewayResolver;
import com.moniewise.moniewise_backend.psp.rubies.RubiesGateway;
import com.moniewise.moniewise_backend.repository.EnvelopeAutoTransferRepository;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.OutboxEventRepository;
import com.moniewise.moniewise_backend.repository.ScheduledTaskRepository;
import com.moniewise.moniewise_backend.repository.TransactionLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

/**
 * Auto-transfers pay their charges from Fee Cover first, like a manual
 * transfer. The reported case: ₦609.52 out of "Offering", a ₦13.00 charge,
 * ₦11.00 free in the wallet and ₦32.85 Fee Cover. It was skipped.
 */
class AutoTransferFeeCoverTest {

    private static final long USER_ID = 7L;
    private static final long ENVELOPE_ID = 42L;

    private final EnvelopeAutoTransferRepository autoTransfers = mock(EnvelopeAutoTransferRepository.class);
    private final EnvelopeRepository envelopes = mock(EnvelopeRepository.class);
    private final WalletService walletService = mock(WalletService.class);
    private final PaymentGatewayResolver gateways = mock(PaymentGatewayResolver.class);
    private final PaymentGateway rubies = mock(PaymentGateway.class);
    private final TransactionLogRepository logs = mock(TransactionLogRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final FeeReserveService feeReserve = mock(FeeReserveService.class);
    private EnvelopeAutoTransferService service;

    @BeforeEach
    void setUp() {
        service = new EnvelopeAutoTransferService(autoTransfers, envelopes, mock(UserService.class), walletService,
                gateways, logs, outbox, mock(ScheduledTaskRepository.class),
                mock(com.moniewise.moniewise_backend.service.ProcessingTransferRecoveryScheduler.class),
                mock(MonnieCacheInvalidationService.class));
        ReflectionTestUtils.setField(service, "feeReserveService", feeReserve);
        // The service runs its steps in short transactions; a no-op manager is enough here.
        org.springframework.transaction.PlatformTransactionManager tm =
                mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        service.setTransactionManager(tm);
        when(logs.findByReferenceForUpdate(anyString()))
                .thenReturn(Optional.of(com.moniewise.moniewise_backend.entity.TransactionLog.builder()
                        .status(com.moniewise.moniewise_backend.enums.TransactionStatus.PENDING)
                        .description("Auto-transfer").build()));

        User user = new User();
        user.setId(USER_ID);
        Budget budget = new Budget();
        ReflectionTestUtils.setField(budget, "id", 5L);
        budget.setUser(user);
        Envelope offering = new Envelope();
        offering.setId(ENVELOPE_ID);
        offering.setName("Offering");
        offering.setBudget(budget);
        offering.setIsAutomated(true);
        offering.setRemainingAmount(new BigDecimal("609.52"));
        offering.setTotalRemainingAmount(new BigDecimal("609.52"));
        when(envelopes.findByIdForUpdate(ENVELOPE_ID)).thenReturn(Optional.of(offering));

        EnvelopeAutoTransfer config = new EnvelopeAutoTransfer();
        config.setUser(user);
        config.setEnvelope(offering);
        config.setBankCode("058");
        config.setBankName("GTBank");
        config.setAccountNumber("0123456789");
        config.setAccountName("Church Account");
        when(autoTransfers.findByEnvelopeId(ENVELOPE_ID)).thenReturn(Optional.of(config));

        WithdrawalQuoteResponse quote = new WithdrawalQuoteResponse();
        quote.setFee(new BigDecimal("3.00"));
        quote.setBankCharge(new BigDecimal("10.00"));
        quote.setStampDuty(BigDecimal.ZERO);
        when(walletService.quoteWithdrawal(any(), eq(USER_ID))).thenReturn(quote);
        when(gateways.resolveByProviderName(RubiesGateway.PROVIDER_NAME)).thenReturn(rubies);
        when(rubies.initiateTransferWithContext(anyString(), any(), anyString(), anyString(), anyString(), anyString(),
                any(), anyString(), anyString())).thenReturn("RUB-123");
    }

    private void walletWith(String free, String feeCover) {
        Wallet w = new Wallet();
        w.setBalance(new BigDecimal(free));
        w.setProviderName(RubiesGateway.PROVIDER_NAME);
        w.setProviderWalletRef("1000006405");
        when(walletService.getWalletByUserId(USER_ID)).thenReturn(w);
        if (feeCover == null) {
            when(feeReserve.getReserve(USER_ID)).thenReturn(null);
        } else {
            FeeReserve r = new FeeReserve();
            r.setBalance(new BigDecimal(feeCover));
            when(feeReserve.getReserve(USER_ID)).thenReturn(r);
        }
    }

    @Test
    void theReportedCaseNowGoesThroughUsingFeeCover() {
        walletWith("11.00", "32.85");

        service.executeAutoTransfer(ENVELOPE_ID);

        InOrder order = inOrder(feeReserve, walletService, rubies);
        order.verify(feeReserve).coverFeesFromReserve(eq(USER_ID), eq(new BigDecimal("13.00")), startsWith("AUTO-EXT-"));
        order.verify(walletService).deductTransferFee(eq(USER_ID), eq(new BigDecimal("13.00")), any(), any());
        order.verify(rubies).initiateTransferWithContext(anyString(), any(), anyString(), anyString(), anyString(),
                anyString(), eq(new BigDecimal("609.52")), anyString(), anyString());
    }

    @Test
    void whenWalletAndFeeCoverTogetherAreShortItIsSkippedAndNothingMoves() {
        walletWith("5.00", "5.00");

        service.executeAutoTransfer(ENVELOPE_ID);

        verify(feeReserve, never()).coverFeesFromReserve(any(), any(), any());
        verify(walletService, never()).deductTransferFee(any(), any(), any(), any());
        verifyNoInteractions(rubies);
        verify(outbox).save(any()); // the "skipped" notice
    }

    @Test
    void withNoFeeCoverTheWalletAlonePays() {
        walletWith("20.00", null);

        service.executeAutoTransfer(ENVELOPE_ID);

        verify(walletService).deductTransferFee(eq(USER_ID), eq(new BigDecimal("13.00")), any(), any());
        verify(rubies).initiateTransferWithContext(anyString(), any(), anyString(), anyString(), anyString(),
                anyString(), any(), anyString(), anyString());
    }

    @Test
    void aRefusedTransferGivesBackTheHoldTheFeeAndTheFeeCover() {
        walletWith("11.00", "32.85");
        when(feeReserve.coverFeesFromReserve(eq(USER_ID), eq(new BigDecimal("13.00")), anyString())).thenReturn(new BigDecimal("13.00"));
        when(rubies.initiateTransferWithContext(anyString(), any(), anyString(), anyString(), anyString(), anyString(),
                any(), anyString(), anyString())).thenThrow(new RuntimeException("Rubies transfer failed [51]"));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> service.executeAutoTransfer(ENVELOPE_ID)); // rethrown so the scheduler retries

        verify(walletService).refundTransferFee(USER_ID, new BigDecimal("13.00"));
        verify(feeReserve).returnCoveredFees(eq(USER_ID), eq(new BigDecimal("13.00")), startsWith("AUTO-EXT-"));
        Envelope offering = envelopes.findByIdForUpdate(ENVELOPE_ID).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(offering.getHeldAmount()));
        org.junit.jupiter.api.Assertions.assertEquals(0, new BigDecimal("609.52").compareTo(offering.getRemainingAmount()));
    }
}
