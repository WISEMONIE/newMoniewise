package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.dto.response.BvnStateDto;
import com.moniewise.moniewise_backend.entity.BvnServiceWaiting;
import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.exception.BvnFallbackIdentityRequiredException;
import com.moniewise.moniewise_backend.exception.BvnProviderUnavailableException;
import com.moniewise.moniewise_backend.repository.BvnServiceWaitingRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Both BVN services were down when someone typed their BVN. They are sent home
 * and told we will let them know. This keeps trying quietly, then tells
 * everyone who is waiting, once each, by notification and by email.
 *
 * <p>The try is a real check for one of the people waiting, through the same
 * two services and in the same order. So "back" means a check worked, and the
 * answer is not wasted: that person finds "Is this you?" ready for them. One
 * try per round, whoever is waiting, and none when nobody is.
 */
@Service
public class BvnWaitingService {

    private static final Logger logger = LoggerFactory.getLogger(BvnWaitingService.class);

    static final String TITLE = "BVN check is back";
    static final String MESSAGE = "Our partner's service is working again. Open Wisemonie to finish opening your account.";
    /** Older apps read "dashboard" and go home. Newer ones also open the BVN screen. */
    public static final String ROUTE = "/dashboard?open=wallet";

    static final Duration FIRST_TRY = Duration.ofMinutes(5);
    static final Duration SLOWEST_TRY = Duration.ofHours(1);
    static final Duration GIVE_UP = Duration.ofDays(7);
    static final int EMAIL_TRIES = 5;

    private final BvnServiceWaitingRepository waiting;
    private final BvnConfirmationService bvn;
    private final WalletOpeningService wallets;
    private final UserRepository users;
    private final NotificationService notifications;
    private final TransactionTemplate tx;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Clock clock = Clock.systemDefaultZone();

    /** When to try next and how long to wait after that. A restart simply tries sooner. */
    private Instant nextTry = Instant.EPOCH;
    private Duration gap = FIRST_TRY;

    public BvnWaitingService(BvnServiceWaitingRepository waiting, BvnConfirmationService bvn,
                             WalletOpeningService wallets, UserRepository users,
                             NotificationService notifications, PlatformTransactionManager transactionManager) {
        this.waiting = waiting;
        this.bvn = bvn;
        this.wallets = wallets;
        this.users = users;
        this.notifications = notifications;
        this.tx = new TransactionTemplate(transactionManager);
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Runs a person's BVN check. If the services are down, remembers to tell them when they are back. */
    public <T> T remembering(Long userId, String number, String firstName, String lastName, String dob,
                             Supplier<T> check) {
        try {
            T answer = check.get();
            worked(userId);
            return answer;
        } catch (BvnProviderUnavailableException down) {
            throw remember(userId, number, firstName, lastName, dob) ? down.willTell() : down;
        }
    }

    private void worked(Long userId) {
        try {
            waiting.stopWaiting(userId);
            tryNow(); // others may be waiting, and the service just answered
        } catch (RuntimeException e) {
            logger.warn("[BVN-WAIT] could not clear the wait for user {}", userId, e);
        }
    }

    /** False when it could not be saved: then nobody is promised a message. */
    private boolean remember(Long userId, String number, String firstName, String lastName, String dob) {
        try {
            boolean first = waiting.findFirstByToldAtIsNullOrderByTriedAtAsc().isEmpty();
            waiting.save(userId, number, cut(firstName, 120), cut(lastName, 120), cut(dob, 20), now());
            if (first) {
                tryIn(FIRST_TRY);
            }
            return true;
        } catch (RuntimeException e) {
            logger.error("[BVN-WAIT] could not save the wait for user {}", userId, e);
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${moniewise.bvn-waiting.fixed-delay-ms:60000}",
            initialDelayString = "${moniewise.bvn-waiting.initial-delay-ms:90000}")
    public void run() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            waiting.removeOlderThan(now().minus(GIVE_UP));
            finishEmails();
            if (clock.instant().isBefore(nextTry())) {
                return;
            }
            if (serviceIsBack()) {
                tellEveryone();
            }
        } catch (RuntimeException e) {
            logger.error("[BVN-WAIT] round failed; will try again", e);
        } finally {
            running.set(false);
        }
    }

    /** Checks the BVN of whoever was tried longest ago. Nobody waiting means nothing is asked. */
    private boolean serviceIsBack() {
        while (true) {
            Optional<BvnServiceWaiting> next = waiting.findFirstByToldAtIsNullOrderByTriedAtAsc();
            if (next.isEmpty()) {
                return false;
            }
            BvnServiceWaiting person = next.get();
            Long userId = person.getUserId();
            if (!stillNeedsIt(userId) || bvn.state(userId).state() != BvnStateDto.State.NONE) {
                waiting.stopWaiting(userId);
                continue;
            }
            waiting.tried(userId, now());
            try {
                bvn.check(userId, person.getBvn(), person.getFirstName(), person.getLastName(),
                        person.getDateOfBirth());
                logger.info("[BVN-WAIT] the BVN service is back (user {} checked)", userId);
                return true;
            } catch (BvnProviderUnavailableException | BvnFallbackIdentityRequiredException down) {
                slowDown();
                return false;
            } catch (IllegalArgumentException refused) {
                if (KycService.refusedWithoutAsking(refused)) {
                    // Our own records said no. That says nothing about the service.
                    tell(userId);
                    continue;
                }
                logger.info("[BVN-WAIT] the BVN service is back (it refused user {}'s BVN)", userId);
                return true;
            }
        }
    }

    private void tellEveryone() {
        while (true) {
            List<BvnServiceWaiting> people = waiting.findTop100ByToldAtIsNullOrderByCreatedAtAsc();
            if (people.isEmpty()) {
                return;
            }
            for (BvnServiceWaiting person : people) {
                tell(person.getUserId());
            }
        }
    }

    /** The notification is queued with the claim, so it goes out once or the claim never happened. */
    private void tell(Long userId) {
        if (!stillNeedsIt(userId)) {
            waiting.stopWaiting(userId);
            return;
        }
        Boolean mine = tx.execute(status -> {
            if (waiting.claim(userId, now()) != 1) {
                return false;
            }
            if (!notifications.sendTitledNotification(String.valueOf(userId), TITLE, MESSAGE,
                    NotificationType.SPECIAL_ANNOUNCEMENT, null, ROUTE)) {
                throw new IllegalStateException("notification not queued for user " + userId);
            }
            return true;
        });
        if (Boolean.TRUE.equals(mine)) {
            email(userId);
        }
    }

    private void finishEmails() {
        for (BvnServiceWaiting person : waiting.findTop100ByToldAtIsNotNullOrderByToldAtAsc()) {
            if (person.getEmailTries() >= EMAIL_TRIES) {
                logger.error("[BVN-WAIT] email to user {} failed {} times; stopping", person.getUserId(), EMAIL_TRIES);
                waiting.finish(person.getUserId());
            } else {
                email(person.getUserId());
            }
        }
    }

    private void email(Long userId) {
        User user = users.findById(userId).orElse(null);
        if (user == null || user.isDeleted()
                || notifications.sendBvnServiceBackEmail(user.getEmail(), firstName(user))) {
            waiting.finish(userId);
        } else {
            waiting.emailFailed(userId);
        }
    }

    private boolean stillNeedsIt(Long userId) {
        return !wallets.hasAccount(userId)
                && users.findById(userId).filter(u -> !u.isDeleted()).isPresent();
    }

    private static String firstName(User user) {
        Object first = user.getProfileData() == null ? null
                : user.getProfileData().getOrDefault("firstName", user.getProfileData().get("name"));
        String name = first == null ? "" : first.toString().trim().split("\\s+")[0];
        return name.isEmpty() ? "there" : name.substring(0, 1).toUpperCase() + name.substring(1);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private synchronized Instant nextTry() {
        return nextTry;
    }

    private synchronized void tryNow() {
        nextTry = Instant.EPOCH;
        gap = FIRST_TRY;
    }

    private synchronized void tryIn(Duration wait) {
        nextTry = clock.instant().plus(wait);
        gap = wait;
    }

    private synchronized void slowDown() {
        gap = gap.multipliedBy(2).compareTo(SLOWEST_TRY) > 0 ? SLOWEST_TRY : gap.multipliedBy(2);
        nextTry = clock.instant().plus(gap);
    }
}
