package com.moniewise.moniewise_backend.controller;

import com.moniewise.moniewise_backend.dto.KycProfileRequestDto;
import com.moniewise.moniewise_backend.dto.KycProfileResponseDto;
import com.moniewise.moniewise_backend.dto.request.BvnConfirmRequest;
import com.moniewise.moniewise_backend.dto.request.BvnVerifyRequest;
import com.moniewise.moniewise_backend.dto.response.BvnStateDto;
import com.moniewise.moniewise_backend.dto.response.BvnVerificationResultDto;
import com.moniewise.moniewise_backend.service.BvnConfirmationService;
import com.moniewise.moniewise_backend.service.BvnWaitingService;
import com.moniewise.moniewise_backend.service.KycService;
import com.moniewise.moniewise_backend.service.UserService;
import com.moniewise.moniewise_backend.service.WalletOpeningService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;

@RestController
@RequestMapping("/api/kyc")
public class KycController {

    private final KycService kycService;
    private final UserService userService;
    private final WalletOpeningService walletOpeningService;
    private final BvnConfirmationService bvnConfirmationService;
    private final BvnWaitingService bvnWaitingService;

    public KycController(KycService kycService,
                         UserService userService,
                         WalletOpeningService walletOpeningService,
                         BvnConfirmationService bvnConfirmationService,
                         BvnWaitingService bvnWaitingService) {
        this.kycService = kycService;
        this.userService = userService;
        this.walletOpeningService = walletOpeningService;
        this.bvnConfirmationService = bvnConfirmationService;
        this.bvnWaitingService = bvnWaitingService;
    }

    /**
     * Returns whether the authenticated user's KYC is fully verified.
     *
     * <p>GET /api/kyc/status
     */
    @GetMapping("/status")
    public ResponseEntity<Boolean> getKycStatus(
            @AuthenticationPrincipal UserDetails userDetails) {
        Long userId = userService.getRequiredUserIdByEmail(userDetails.getUsername());
        return ResponseEntity.ok(kycService.isUserVerified(userId));
    }

    /**
     * Creates or updates the user's KYC profile (source of funds, source of
     * wealth, BVN stored locally).  Does NOT call SecureWave.
     *
     * <p>POST /api/kyc/profile
     */
    @PostMapping("/profile")
    public ResponseEntity<KycProfileResponseDto> createOrUpdateProfile(
            @AuthenticationPrincipal UserDetails userDetails,
            @Valid @RequestBody KycProfileRequestDto request) {
        Long userId = userService.getRequiredUserIdByEmail(userDetails.getUsername());
        KycProfileResponseDto response = kycService.createOrUpdateProfile(userId, request);
        return ResponseEntity.ok(response);
    }

    /**
     * Verifies the user's BVN in real-time via SecureWave, persists all
     * returned identity data, and marks the profile as VERIFIED.
     *
     * <p>POST /api/kyc/bvn/verify
     *
     * <p>Request body:
     * <pre>
     * {
     *   "bvn": "22435553718"
     * }
     * </pre>
     *
     * <p>Response: full {@link BvnVerificationResultDto} containing personal
     * info, residential info, enrolment details, and watchlist status.
     */
    @PostMapping("/bvn/verify")
    public ResponseEntity<?> verifyBvn(
            @AuthenticationPrincipal UserDetails userDetails,
            @Valid @RequestBody BvnVerifyRequest request) {
        Long userId = userService.getRequiredUserIdByEmail(userDetails.getUsername());
        if (request.isAskFirst()) {
            return ResponseEntity.ok(remembering(userId, request, () -> bvnConfirmationService.check(
                    userId,
                    request.getBvn(),
                    request.getFirstName(),
                    request.getLastName(),
                    request.getDateOfBirth())));
        }
        // email + phone come from the authenticated user's record. The client
        // sends the BVN, and the name fields only when the fallback needs them.
        BvnVerificationResultDto result = remembering(userId, request, () -> kycService.verifyBvnWithProvider(
                userId,
                request.getBvn(),
                request.getFirstName(),
                request.getLastName(),
                request.getDateOfBirth()));
        // A verified BVN opens the account in this same request, so the app
        // closing cannot leave the user without one. Saving the profile never
        // opens an account. A bank failure does not fail the check: the
        // "wallet" field tells the Open Wallet screen what happened, with a
        // customer-safe reason and whether "Try again" can help.
        result.setWallet(walletOpeningService.openAfterBvnCheck(userId).toResponse());
        return ResponseEntity.ok(result);
    }

    /** When both BVN services are down, the customer is told once they are back. */
    private <T> T remembering(Long userId, BvnVerifyRequest request, java.util.function.Supplier<T> check) {
        return bvnWaitingService.remembering(userId, request.getBvn(), request.getFirstName(),
                request.getLastName(), request.getDateOfBirth(), check);
    }

    /**
     * Where the customer is between typing a BVN and having an account, so an
     * app that was closed or lost its connection can carry on from there.
     *
     * <p>GET /api/kyc/bvn/state
     */
    @GetMapping("/bvn/state")
    public ResponseEntity<BvnStateDto> bvnState(@AuthenticationPrincipal UserDetails userDetails) {
        return ResponseEntity.ok(bvnConfirmationService.state(
                userService.getRequiredUserIdByEmail(userDetails.getUsername())));
    }

    /**
     * "Yes, that's me": opens the account. Safe to send again after a lost reply.
     *
     * <p>POST /api/kyc/bvn/confirm
     */
    @PostMapping("/bvn/confirm")
    public ResponseEntity<BvnStateDto> confirmBvn(
            @AuthenticationPrincipal UserDetails userDetails,
            @Valid @RequestBody BvnConfirmRequest request) {
        return ResponseEntity.ok(bvnConfirmationService.confirm(
                userService.getRequiredUserIdByEmail(userDetails.getUsername()), request.getConfirmationId()));
    }

    /**
     * "No, change BVN": forgets the check. Nothing was opened or saved.
     *
     * <p>POST /api/kyc/bvn/reject
     */
    @PostMapping("/bvn/reject")
    public ResponseEntity<Void> rejectBvn(
            @AuthenticationPrincipal UserDetails userDetails,
            @Valid @RequestBody BvnConfirmRequest request) {
        bvnConfirmationService.reject(
                userService.getRequiredUserIdByEmail(userDetails.getUsername()), request.getConfirmationId());
        return ResponseEntity.noContent().build();
    }
}
