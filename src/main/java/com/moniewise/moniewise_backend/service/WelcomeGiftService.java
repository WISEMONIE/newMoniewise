package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.EngagementNudgeNotification;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.EngagementNudgeCampaign;
import com.moniewise.moniewise_backend.enums.EngagementNudgeChannel;
import com.moniewise.moniewise_backend.enums.EngagementNudgeSegment;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.repository.BudgetRepository;
import com.moniewise.moniewise_backend.repository.EngagementNudgeNotificationRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The welcome gift: a new customer's first budget has no setup fee, shown to
 * them as a gift they claim by creating that budget.
 *
 * <ul>
 *   <li>Who: joined less than {@link #WINDOW_DAYS} days ago, never had a
 *       budget, and the setup fee is above zero (otherwise there is no gift).</li>
 *   <li>The app asks {@link #offerFor} and shows the gift card at most once a day.</li>
 *   <li>Pushes: at most {@link #PUSH_DAYS}.length, on those days after sign-up,
 *       one per day at most. A customer who joined before this shipped gets
 *       only the latest step due, never a backlog.</li>
 *   <li>The first budget sends "gift claimed" once.</li>
 * </ul>
 */
@Service
public class WelcomeGiftService {

    private static final Logger logger = LoggerFactory.getLogger(WelcomeGiftService.class);

    static final int WINDOW_DAYS = 30;
    static final int[] PUSH_DAYS = {1, 3, 7, 14, 25};
    static final String CLAIM_ROUTE = "/create_budget";
    static final String DEFAULT_IMAGE = "/images/welcome-gift.jpg";
    static final String IMAGE_CONFIG_KEY = "welcome_gift.image_url";
    private static final long PUSH_TTL_SECONDS = 12 * 3600L;

    public record Offer(BigDecimal amount, LocalDateTime expiresAt, String imageUrl) {}

    private final UserRepository users;
    private final BudgetRepository budgets;
    private final SystemConfigService config;
    private final EngagementNudgeNotificationRepository sent;
    private final NotificationService notifications;
    private final AuthSessionService sessions;
    private final TransactionTemplate tx;

    public WelcomeGiftService(UserRepository users,
                              BudgetRepository budgets,
                              SystemConfigService config,
                              EngagementNudgeNotificationRepository sent,
                              NotificationService notifications,
                              AuthSessionService sessions,
                              PlatformTransactionManager transactionManager) {
        this.users = users;
        this.budgets = budgets;
        this.config = config;
        this.sent = sent;
        this.notifications = notifications;
        this.sessions = sessions;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** The gift this customer can claim now, if any. */
    public Optional<Offer> offerFor(User user, LocalDateTime now) {
        if (user == null || user.getId() == null || user.isDeleted() || user.getCreatedAt() == null) {
            return Optional.empty();
        }
        LocalDateTime expiresAt = user.getCreatedAt().plusDays(WINDOW_DAYS);
        if (!now.isBefore(expiresAt)) {
            return Optional.empty();
        }
        BigDecimal fee = setupFee();
        if (fee.signum() <= 0) {
            return Optional.empty();
        }
        if (budgets.countByUserId(user.getId()) > 0) {
            return Optional.empty();
        }
        return Optional.of(new Offer(fee, expiresAt, imageUrl()));
    }

    /** Daily, Lagos morning: the next gift push for each customer it is due for. */
    @Scheduled(cron = "${moniewise.welcome-gift.cron:0 30 10 * * ?}", zone = "Africa/Lagos")
    public void sendDuePushes() {
        LocalDateTime now = LocalDateTime.now();
        List<User> candidates = users.findWelcomeGiftCandidates(now.minusDays(WINDOW_DAYS));
        int count = 0;
        for (User user : candidates) {
            try {
                Boolean pushed = tx.execute(status -> sendDuePush(user, now));
                if (Boolean.TRUE.equals(pushed)) {
                    count++;
                }
            } catch (RuntimeException e) {
                logger.warn("[WELCOME-GIFT] Push failed for user={}: {}", user.getId(), e.getClass().getSimpleName());
            }
        }
        if (count > 0) {
            logger.info("[WELCOME-GIFT] Sent {} gift push(es)", count);
        }
    }

    /** Sends this customer's due gift push. True when one was queued. */
    boolean sendDuePush(User user, LocalDateTime now) {
        Optional<Offer> offer = offerFor(user, now);
        if (offer.isEmpty()) {
            return false;
        }
        long days = ChronoUnit.DAYS.between(user.getCreatedAt(), now);
        int step = dueStep(days);
        if (step < 0) {
            return false;
        }
        for (int later = step; later < PUSH_DAYS.length; later++) {
            if (sent.existsByUserIdAndCampaignAndOccasionKey(user.getId(), EngagementNudgeCampaign.WELCOME_GIFT, key(later))) {
                return false;
            }
        }
        if (sessions.getActivePushTargets(user.getId()).isEmpty()) {
            return false; // nothing recorded, so it goes out once they can get pushes
        }
        String[] copy = copy(step, firstName(user), daysLeft(offer.get().expiresAt(), now));
        record(user.getId(), step, now);
        notifications.enqueuePushOnlyNotification(
                user.getId(), NotificationType.WELCOME_GIFT, copy[0], copy[1], CLAIM_ROUTE, PUSH_TTL_SECONDS);
        return true;
    }

    /**
     * After the first budget is saved (same transaction): tells the customer
     * the gift was used. Nothing when the fee is zero, so there was no gift.
     */
    public void onFirstBudgetCreated(Long userId, long durationDays) {
        BigDecimal fee = setupFee();
        if (userId == null || fee.signum() <= 0) {
            return;
        }
        BigDecimal covered = fee.multiply(BigDecimal.valueOf((long) Math.ceil(Math.max(1, durationDays) / 30.0)));
        notifications.sendTitledNotification(
                String.valueOf(userId),
                "Gift claimed! 🎉",
                "Your ₦" + money(covered) + " gift covered the setup fee on your first budget.",
                NotificationType.WELCOME_GIFT_CLAIMED,
                null,
                "/budget");
    }

    /** The last step whose day has come, or -1. */
    static int dueStep(long daysSinceSignup) {
        int step = -1;
        for (int i = 0; i < PUSH_DAYS.length; i++) {
            if (daysSinceSignup >= PUSH_DAYS[i]) {
                step = i;
            }
        }
        return step;
    }

    static String[] copy(int step, String firstName, long daysLeft) {
        String name = firstName == null || firstName.isBlank() ? null : firstName;
        return switch (step) {
            case 0 -> new String[]{
                    name == null ? "Congratulations! 🎁" : "Congratulations, " + name + "! 🎁",
                    "You have a free gift from Wisemonie. Tap to claim it."};
            case 1 -> new String[]{"Your gift is waiting",
                    "We saved a free gift just for you. Tap to claim it."};
            case 2 -> new String[]{
                    name == null ? "You haven't claimed your gift yet" : name + ", you haven't claimed your gift yet",
                    "It only takes a few minutes. Tap to claim it now."};
            case 3 -> new String[]{"Your free gift is still here",
                    "Don't miss out. Tap to claim your gift from Wisemonie."};
            default -> new String[]{
                    daysLeft <= 1 ? "Your gift expires today" : "Your gift expires in " + daysLeft + " days",
                    "Claim your free gift before it's gone."};
        };
    }

    static long daysLeft(LocalDateTime expiresAt, LocalDateTime now) {
        long hours = Math.max(0, Duration.between(now, expiresAt).toHours());
        return Math.max(1, (hours + 23) / 24);
    }

    static String firstName(User user) {
        Object raw = user.getProfileData() == null ? null : user.getProfileData().get("name");
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        String first = raw.toString().trim().split("\\s+")[0];
        return first.substring(0, 1).toUpperCase(Locale.ROOT) + first.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String key(int step) {
        return "STEP_" + (step + 1);
    }

    private void record(Long userId, int step, LocalDateTime now) {
        EngagementNudgeNotification row = new EngagementNudgeNotification();
        row.setUserId(userId);
        row.setCampaign(EngagementNudgeCampaign.WELCOME_GIFT);
        row.setSegment(EngagementNudgeSegment.NO_BUDGET_YET);
        row.setChannel(EngagementNudgeChannel.PUSH);
        row.setOccasionKey(key(step));
        row.setCopyKey("welcome_gift_" + (step + 1));
        row.setSentDate(now.toLocalDate());
        row.setSentAt(now);
        sent.save(row);
    }

    private BigDecimal setupFee() {
        BigDecimal fee = config.getBigDecimal(SystemConfigService.BUDGET_CREATION_FEE, BigDecimal.ZERO);
        return fee == null ? BigDecimal.ZERO : fee;
    }

    private String imageUrl() {
        String configured = config.getString(IMAGE_CONFIG_KEY, DEFAULT_IMAGE);
        return configured == null || configured.isBlank() ? DEFAULT_IMAGE : configured.trim();
    }

    static String money(BigDecimal amount) {
        BigDecimal a = amount.setScale(2, RoundingMode.HALF_UP);
        return new DecimalFormat(a.stripTrailingZeros().scale() <= 0 ? "#,##0" : "#,##0.00").format(a);
    }
}
