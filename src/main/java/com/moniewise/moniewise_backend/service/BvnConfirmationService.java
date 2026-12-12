package com.moniewise.moniewise_backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.moniewise.moniewise_backend.dto.response.BvnStateDto;
import com.moniewise.moniewise_backend.dto.response.BvnStateDto.State;
import com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto;
import com.moniewise.moniewise_backend.entity.BvnConfirmation;
import com.moniewise.moniewise_backend.entity.KycProfile;
import com.moniewise.moniewise_backend.exception.BvnConfirmationException;
import com.moniewise.moniewise_backend.repository.BvnConfirmationRepository;
import com.moniewise.moniewise_backend.repository.KycProfileRepository;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.utils.DateOfBirth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * "Is this you?" between the BVN check and the bank account.
 *
 * <p>Every step is safe to repeat and safe to lose: the app can close or the
 * network can drop at any point, and {@link #state} says where to carry on.
 * Nothing reaches the KYC profile, and so no account can open, before "Yes".
 */
@Service
public class BvnConfirmationService {

    private static final Logger logger = LoggerFactory.getLogger(BvnConfirmationService.class);

    /** How long an unanswered check waits. After that the BVN is asked for again. */
    static final Duration KEEP = Duration.ofHours(24);

    private final KycService kycService;
    private final WalletOpeningService walletOpeningService;
    private final BvnConfirmationRepository confirmations;
    private final KycProfileRepository kycProfiles;
    private final UserRepository users;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public BvnConfirmationService(KycService kycService,
                                  WalletOpeningService walletOpeningService,
                                  BvnConfirmationRepository confirmations,
                                  KycProfileRepository kycProfiles,
                                  UserRepository users,
                                  PlatformTransactionManager transactionManager,
                                  ObjectMapper objectMapper) {
        this.kycService = kycService;
        this.walletOpeningService = walletOpeningService;
        this.confirmations = confirmations;
        this.kycProfiles = kycProfiles;
        this.users = users;
        this.tx = new TransactionTemplate(transactionManager);
        this.json = objectMapper.copy().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** Where the customer is now. Reads only; never calls the BVN checker or the bank. */
    public BvnStateDto state(Long userId) {
        if (walletOpeningService.hasAccount(userId)) {
            return BvnStateDto.of(State.READY);
        }
        return waiting(userId).map(this::ask)
                .or(() -> confirmedProfile(userId).map(BvnConfirmationService::confirmed))
                .orElseGet(() -> BvnStateDto.of(State.NONE));
    }

    /**
     * Checks a BVN and holds the answer for "Is this you?". Asking again with
     * the same BVN, after a lost reply for example, returns the held answer
     * without a second paid check.
     */
    public BvnStateDto check(Long userId, String bvn, String firstName, String lastName, String dateOfBirth) {
        if (walletOpeningService.hasAccount(userId)) {
            return BvnStateDto.of(State.READY);
        }
        Optional<KycProfile> same = confirmedProfile(userId).filter(p -> bvn.equals(p.getBvn()));
        if (same.isPresent()) {
            return confirmed(same.get());
        }
        Optional<BvnConfirmation> held = waiting(userId).filter(c -> bvn.equals(c.getBvn()));
        if (held.isPresent()) {
            return ask(held.get());
        }
        BvnVerificationResultDto identity = kycService.checkBvn(userId, bvn, firstName, lastName, dateOfBirth);
        return ask(tx.execute(status -> {
            users.findByIdForUpdate(userId);
            BvnConfirmation c = confirmations.findById(userId).orElseGet(BvnConfirmation::new);
            if (c.getUserId() != null && bvn.equals(c.getBvn()) && isFresh(c)) {
                return c; // the same check sent twice; keep the first answer
            }
            c.setUserId(userId);
            c.setConfirmationId(UUID.randomUUID().toString());
            c.setBvn(bvn);
            c.setIdentity(write(identity));
            c.setCreatedAt(LocalDateTime.now());
            return confirmations.save(c);
        }));
    }

    /**
     * "Yes, that's me": saves the BVN and identity in one transaction, then
     * opens the account. Once saved, the account opens even if the app is
     * gone: WalletOpeningService retries until the bank answers.
     */
    public BvnStateDto confirm(Long userId, String confirmationId) {
        if (!walletOpeningService.hasAccount(userId)) {
            tx.executeWithoutResult(status -> {
                users.findByIdForUpdate(userId); // a double tap waits here for the first one
                Optional<BvnConfirmation> held = waiting(userId);
                if (held.isPresent()) {
                    BvnConfirmation c = held.get();
                    if (!c.getConfirmationId().equals(confirmationId)) {
                        throw new BvnConfirmationException();
                    }
                    kycService.saveConfirmedBvn(userId, c.getBvn(), read(c));
                } else if (confirmedProfile(userId).isEmpty()) {
                    throw new BvnConfirmationException();
                }
            });
        }
        WalletOpeningService.OpeningOutcome outcome = walletOpeningService.openAfterBvnCheck(userId);
        return new BvnStateDto(outcome.isOpened() ? State.READY : State.CONFIRMED,
                null, null, null, null, outcome.toResponse());
    }

    /** "No": forgets the check. A check that is already gone, or a newer one, is left alone. */
    public void reject(Long userId, String confirmationId) {
        confirmations.remove(userId, confirmationId);
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
    public void removeUnanswered() {
        int removed = confirmations.removeOlderThan(LocalDateTime.now().minus(KEEP));
        if (removed > 0) {
            logger.info("[KYC] Removed {} BVN check(s) nobody confirmed", removed);
        }
    }

    private Optional<BvnConfirmation> waiting(Long userId) {
        return confirmations.findById(userId).filter(BvnConfirmationService::isFresh);
    }

    private static boolean isFresh(BvnConfirmation c) {
        return c.getCreatedAt().isAfter(LocalDateTime.now().minus(KEEP));
    }

    private Optional<KycProfile> confirmedProfile(Long userId) {
        return kycProfiles.findFirstByUserIdOrderByCreatedAtAsc(userId)
                .filter(KycProfile::isBvnVerified)
                .filter(p -> p.getKycStatus() == KycProfile.KycStatus.VERIFIED);
    }

    private BvnStateDto ask(BvnConfirmation c) {
        BvnVerificationResultDto who = read(c);
        return new BvnStateDto(State.CONFIRM, c.getConfirmationId(),
                who.getFirstName(), who.getLastName(), DateOfBirth.toIso(who.getDateOfBirth()), null);
    }

    private static BvnStateDto confirmed(KycProfile who) {
        return new BvnStateDto(State.CONFIRMED, null,
                who.getFirstName(), who.getLastName(), DateOfBirth.toIso(who.getDateOfBirth()), null);
    }

    private String write(BvnVerificationResultDto identity) {
        try {
            return json.writeValueAsString(identity);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not save the BVN check");
        }
    }

    private BvnVerificationResultDto read(BvnConfirmation c) {
        try {
            return json.readValue(c.getIdentity(), BvnVerificationResultDto.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read the BVN check");
        }
    }
}
