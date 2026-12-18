package com.moniewise.moniewise_backend.aml;

import com.moniewise.moniewise_backend.entity.Budget;
import com.moniewise.moniewise_backend.entity.Envelope;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.entity.Wallet;
import com.moniewise.moniewise_backend.enums.BudgetStatus;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.enums.WalletStatus;
import com.moniewise.moniewise_backend.repository.BudgetRepository;
import com.moniewise.moniewise_backend.repository.EnvelopeRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.repository.WalletRepository;
import com.moniewise.moniewise_backend.service.EnvelopeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.UndeclaredThrowableException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A daily envelope made today, before its opening time, stays shut until that
 * time. The scheduled release opens it then.
 *
 * Before the fix, any read of what the user may spend (the home screen asks on
 * every load) opened the whole day's share at once, because the "not before the
 * opening time" check was skipped for envelopes made today. At the opening time
 * the release then set another full share, so day one got two and the last day
 * came up short. Skipped unless AML_IT=true.
 */
@SpringBootTest(properties = "moniewise.outbox.worker.fixed-delay-ms=3600000")
@EnabledIfEnvironmentVariable(named = "AML_IT", matches = "true")
class DailyFirstOpeningIntegrationTest {

    private static final ZoneId LAGOS = ZoneId.of("Africa/Lagos");
    private static final BigDecimal SHARE = new BigDecimal("1000");

    @Autowired private UserRepository users;
    @Autowired private WalletRepository wallets;
    @Autowired private BudgetRepository budgets;
    @Autowired private EnvelopeRepository envelopes;
    @Autowired private EnvelopeService envelopeService;
    @Autowired private PlatformTransactionManager txManager;

    private String email;

    /** The clock is real, so the opening time is set an hour from now or earlier today. */
    private static void needAnHourAhead() {
        assumeTrue(LocalTime.now(LAGOS).isBefore(LocalTime.of(22, 55)), "an hour from now must still be today");
    }

    private static void needAnHourBehind() {
        assumeTrue(LocalTime.now(LAGOS).isAfter(LocalTime.of(0, 7)), "the envelope must be made today, after midnight");
    }

    private Envelope foodMadeToday(LocalTime opensAt, LocalDateTime lastOpened, BigDecimal pocket) {
        LocalDateTime now = LocalDateTime.now(LAGOS);
        String tag = UUID.randomUUID().toString().substring(0, 8);

        User u = new User();
        u.setEmail("daily-it-" + tag + "@example.test");
        u.setPhone("0807" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999));
        u.setPassword("not-used");
        u.setRole(Role.USER);
        u.setVerified(true);
        u.setCreatedAt(now.minusDays(30));
        u = users.saveAndFlush(u);
        email = u.getEmail();

        Wallet w = new Wallet();
        w.setUser(u);
        w.setBalance(BigDecimal.ZERO);
        w.setStatus(WalletStatus.ACTIVE);
        w.setAccountNumber("9" + ThreadLocalRandom.current().nextLong(100_000_000L, 999_999_999L));
        w.setProviderName("RUBIES");
        w.setProviderWalletRef(w.getAccountNumber());
        w.setUpdatedAt(now);
        wallets.saveAndFlush(w);

        Budget b = new Budget();
        b.setUser(u);
        b.setName("Two weeks " + tag);
        b.setOriginalAmount(new BigDecimal("14000"));
        b.setFeeAmount(BigDecimal.ZERO);
        b.setTotalAmount(new BigDecimal("14000"));
        b.setAllocatedAmount(new BigDecimal("14000"));
        b.setRemainingAmount(new BigDecimal("14000"));
        b.setDurationDays(14);
        b.setStartDate(now.toLocalDate());
        b.setEndDate(now.toLocalDate().plusDays(13));
        b.setStatus(BudgetStatus.ACTIVE);
        b = budgets.saveAndFlush(b);

        Map<String, Object> conditions = new HashMap<>();
        conditions.put("type", "daily");
        conditions.put("disbursementTime", opensAt.format(DateTimeFormatter.ofPattern("HH:mm")));
        conditions.put("limit", 1000);
        conditions.put("category", "Food");

        Envelope e = new Envelope();
        e.setBudget(b);
        e.setName("Food");
        e.setAmount(new BigDecimal("14000"));
        e.setInitialAmount(new BigDecimal("14000"));
        e.setTotalRemainingAmount(new BigDecimal("14000"));
        e.setRemainingAmount(pocket);
        e.setConditions(conditions);
        e.setCreatedAt(now.minusMinutes(5));
        e.setLastDisbursedAt(lastOpened);
        e.setNextDisbursementAt(now.toLocalDate().atTime(opensAt));
        return envelopes.saveAndFlush(e);
    }

    private BigDecimal spendable(Envelope e) {
        return new TransactionTemplate(txManager)
                .execute(s -> envelopeService.getRemainingLimit(e.getId(), email));
    }

    private BigDecimal pocket(Envelope e) {
        return envelopes.findById(e.getId()).orElseThrow().getRemainingAmount();
    }

    @Test
    void madeBeforeItsOpeningTimeItStaysShutUntilThen() {
        needAnHourAhead();
        LocalTime inAnHour = LocalTime.now(LAGOS).plusHours(1).withSecond(0).withNano(0);
        Envelope e = foodMadeToday(inAnHour, null, BigDecimal.ZERO);

        assertEquals(0, BigDecimal.ZERO.compareTo(spendable(e)),
                "before the fix the whole day's share opened here, an hour early");
        assertEquals(0, BigDecimal.ZERO.compareTo(pocket(e)), "nothing may be written open either");

        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            Envelope fresh = envelopes.findById(e.getId()).orElseThrow();
            BigDecimal shown = ReflectionTestUtils.invokeMethod(envelopeService, "getSpendableBalance", fresh);
            assertEquals(0, BigDecimal.ZERO.compareTo(shown), "the envelope screen shows nothing open yet");
            Throwable thrown = assertThrows(Throwable.class, () -> ReflectionTestUtils.invokeMethod(envelopeService,
                    "validateTransferRules", fresh, fresh.getBudget(), LocalDateTime.now(LAGOS)));
            Throwable cause = thrown instanceof UndeclaredThrowableException ? thrown.getCause() : thrown;
            assertEquals(IllegalArgumentException.class, cause.getClass());
        });
    }

    @Test
    void openedWhenItWasMadeItStaysOpen() {
        needAnHourAhead();
        LocalTime inAnHour = LocalTime.now(LAGOS).plusHours(1).withSecond(0).withNano(0);
        Envelope e = foodMadeToday(inAnHour, LocalDateTime.now(LAGOS).minusMinutes(5), SHARE);

        assertEquals(0, SHARE.compareTo(spendable(e)), "a share opened at creation stays spendable");
        assertEquals(0, SHARE.compareTo(pocket(e)));
    }

    @Test
    void afterItsOpeningTimeTheDaysShareIsThere() {
        needAnHourBehind();
        LocalTime now = LocalTime.now(LAGOS);
        LocalTime anHourAgo = now.isAfter(LocalTime.of(1, 0))
                ? now.minusHours(1).withSecond(0).withNano(0)
                : LocalTime.MIDNIGHT; // an hour ago was yesterday
        Envelope e = foodMadeToday(anHourAgo, null, BigDecimal.ZERO);

        assertEquals(0, SHARE.compareTo(spendable(e)), "once the time has passed, today's share is open");
    }
}
