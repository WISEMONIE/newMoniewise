package com.moniewise.moniewise_backend.controller;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.security.AuthenticatedUserHolder;
import com.moniewise.moniewise_backend.service.TransferOnceService;
import com.moniewise.moniewise_backend.service.UserService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * "What happened to the transfer I just sent?" The app asks this when the line dropped before our
 * answer reached it. Everyone can only ask about their own transfers.
 */
@RestController
@RequestMapping("/transfers/{code}")
public class TransferCodeController {

    private final TransferOnceService transferOnce;
    private final UserService userService;
    private final AuthenticatedUserHolder userHolder;

    public TransferCodeController(TransferOnceService transferOnce, UserService userService,
                                  AuthenticatedUserHolder userHolder) {
        this.transferOnce = transferOnce;
        this.userService = userService;
        this.userHolder = userHolder;
    }

    @GetMapping
    public ResponseEntity<?> status(@PathVariable String code, Principal principal) {
        return reply(transferOnce.find(userId(principal), code));
    }

    /** Stops a transfer that never reached us, so it cannot go out later. One that did reach us is left alone. */
    @PostMapping("/close")
    public ResponseEntity<?> close(@PathVariable String code, Principal principal) {
        return reply(transferOnce.close(userId(principal), code));
    }

    private Long userId(Principal principal) {
        User user = userHolder.isPresent() ? userHolder.getUser() : userService.findByEmail(principal.getName());
        return user.getId();
    }

    private static ResponseEntity<?> reply(TransferOnceService.Answer answer) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("transferStatus", answer.state().name());
        body.put("reference", answer.reference());
        body.put("message", TransferOnceService.explain(answer.state()));
        return ResponseEntity.ok(body);
    }
}
