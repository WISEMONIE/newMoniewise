package com.moniewise.moniewise_backend.controller;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Everything the app's home screen needs, in one request. On a weak connection
 * one request arrives far more often than five, and the user is checked once.
 *
 * <p>Each part is exactly what its own endpoint returns, because it comes from
 * that endpoint's code. Those endpoints stay: older apps use them, and the app
 * asks them for any part listed in {@code missing}.
 *
 * <p>The AI tip is not here. It can wait on Gemini, and the balance must not.
 */
@RestController
@RequestMapping("/home")
@RequiredArgsConstructor
@Slf4j
public class HomeController {

    /** Marks that the database did not answer, so later parts are not tried. Never sent to the app. */
    private static final String NO_DATABASE = "";

    private final WalletController wallets;
    private final BudgetController budgets;
    private final UserController users;
    private final NotificationController notifications;

    @GetMapping
    public ResponseEntity<Map<String, Object>> getHome(Authentication authentication) {
        Map<String, Object> home = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();

        add(home, missing, "wallet", () -> wallets.openedWallet(authentication));
        add(home, missing, "dashboard", () -> bodyOf(budgets.getDashboard(authentication)));
        add(home, missing, "profile", () -> bodyOf(users.getCurrentUser()));
        add(home, missing, "unread", () -> bodyOf(
                notifications.getUnreadCount((UserDetails) authentication.getPrincipal())));
        add(home, missing, "feeReserve", () -> bodyOf(wallets.getFeeReserve(authentication)));

        missing.remove(NO_DATABASE);
        HttpStatus status = home.isEmpty() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.OK;
        home.put("missing", missing);
        return ResponseEntity.status(status).body(home);
    }

    /** A part that fails is named in {@code missing}. It never shows as zero or hides the others. */
    private void add(Map<String, Object> home, List<String> missing, String name, Supplier<Object> part) {
        // Each try can wait 45 seconds for a connection; five in a row would hold the phone for minutes.
        if (missing.contains(NO_DATABASE)) {
            missing.add(name);
            return;
        }
        Object value = null;
        try {
            value = part.get();
        } catch (CannotCreateTransactionException | DataAccessResourceFailureException e) {
            log.warn("[Home] No database while loading {}: {}", name, e.toString());
            missing.add(NO_DATABASE);
        } catch (RuntimeException e) {
            log.warn("[Home] Could not load {}: {}", name, e.toString());
        }
        if (value == null) {
            missing.add(name);
        } else {
            home.put(name, value);
        }
    }

    private static Object bodyOf(ResponseEntity<?> response) {
        return response.getStatusCode().is2xxSuccessful() ? response.getBody() : null;
    }
}
