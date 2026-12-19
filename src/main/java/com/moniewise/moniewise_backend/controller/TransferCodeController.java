package com.moniewise.moniewise_backend.controller;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.exception.EntityNotFoundException;
import com.moniewise.moniewise_backend.receipt.ReceiptService;
import com.moniewise.moniewise_backend.security.AuthenticatedUserHolder;
import com.moniewise.moniewise_backend.service.TransferOnceService;
import com.moniewise.moniewise_backend.service.UserService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
    private final ReceiptService receiptService;

    public TransferCodeController(TransferOnceService transferOnce, UserService userService,
                                  AuthenticatedUserHolder userHolder, ReceiptService receiptService) {
        this.transferOnce = transferOnce;
        this.userService = userService;
        this.userHolder = userHolder;
        this.receiptService = receiptService;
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

    /** The receipt of a transfer just made. The app knows its code before it knows its number in the history. */
    @GetMapping("/receipt")
    public ResponseEntity<byte[]> receipt(@PathVariable String code,
                                          @RequestParam(defaultValue = "pdf") String format,
                                          Principal principal) {
        Long userId = userId(principal);
        boolean png = ReceiptService.pngFormat(format);
        Long logId = transferOnce.historyId(userId, code)
                .orElseThrow(() -> new EntityNotFoundException("Transaction not found"));
        return receiptService.render(logId, userId, png).asDownload();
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
