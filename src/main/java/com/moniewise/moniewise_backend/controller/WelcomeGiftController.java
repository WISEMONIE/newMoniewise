package com.moniewise.moniewise_backend.controller;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.repository.UserRepository;
import com.moniewise.moniewise_backend.service.WelcomeGiftService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Whether the signed-in customer has a welcome gift to claim (the app's gift card). */
@RestController
public class WelcomeGiftController {

    private final WelcomeGiftService gifts;
    private final UserRepository users;

    public WelcomeGiftController(WelcomeGiftService gifts, UserRepository users) {
        this.gifts = gifts;
        this.users = users;
    }

    @GetMapping("/users/welcome-gift")
    public ResponseEntity<Map<String, Object>> welcomeGift(Authentication authentication) {
        Map<String, Object> body = new LinkedHashMap<>();
        Optional<WelcomeGiftService.Offer> offer = users.findByEmail(authentication.getName())
                .flatMap(user -> gifts.offerFor(user, LocalDateTime.now()));
        body.put("eligible", offer.isPresent());
        offer.ifPresent(o -> {
            body.put("amount", o.amount());
            body.put("expiresAt", o.expiresAt().toString());
            body.put("imageUrl", o.imageUrl());
            body.put("claimRoute", "/create_budget");
        });
        return ResponseEntity.ok(body);
    }
}
