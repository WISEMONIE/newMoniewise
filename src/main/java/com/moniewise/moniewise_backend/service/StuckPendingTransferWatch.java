package com.moniewise.moniewise_backend.service;

import com.moniewise.moniewise_backend.entity.User;
import com.moniewise.moniewise_backend.enums.NotificationType;
import com.moniewise.moniewise_backend.enums.Role;
import com.moniewise.moniewise_backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bank transfers save a PENDING log, call the bank with no database connection
 * held, then record the result. If the server stops between those steps, the log
 * stays PENDING with the money held. That needs a person to check with the bank,
 * so this job only reports it: an ERROR in the logs, and one alert to the admins
 * (in-app and push) per stuck transfer. It never moves money: the bank's status
 * check needs the bank's session ID, which a crash before step 3 never saved, and
 * guessing "failed" could refund a transfer that actually went through.
 */
@Component
public class StuckPendingTransferWatch {

    private static final Logger logger = LoggerFactory.getLogger(StuckPendingTransferWatch.class);

    public static final String STUCK_PENDING_SQL = """
            SELECT reference, user_id, amount, created_at
            FROM transaction_logs
            WHERE status = 'PENDING'
              AND created_at < now() - interval '15 minutes'
              AND created_at > now() - interval '7 days'
              AND reference NOT LIKE '%-FEE'
              AND (reference LIKE 'WP2P-RB-DB-%'
                   OR reference LIKE 'P2P-RB-DB-P2P-RB-%'
                   OR reference LIKE 'P2P-RB-SV-DB-P2P-RB-SV-%'
                   OR reference LIKE 'EXT-%'
                   OR reference LIKE 'AUTO-EXT-%')
            ORDER BY created_at
            LIMIT 50
            """;

    private final JdbcTemplate jdbc;
    private final UserRepository userRepository;
    private final NotificationService notificationService;
    /** References already sent to the admins, so each stuck transfer alerts once. */
    private final Set<String> alerted = ConcurrentHashMap.newKeySet();

    public StuckPendingTransferWatch(JdbcTemplate jdbc, UserRepository userRepository,
                                     NotificationService notificationService) {
        this.jdbc = jdbc;
        this.userRepository = userRepository;
        this.notificationService = notificationService;
    }

    @Scheduled(fixedDelay = 15 * 60 * 1000L, initialDelay = 5 * 60 * 1000L)
    public void report() {
        try {
            List<Map<String, Object>> stuck = jdbc.queryForList(STUCK_PENDING_SQL);
            for (Map<String, Object> row : stuck) {
                logger.error("[StuckTransfer] Still PENDING after 15 min — check with the bank before refunding: "
                                + "ref={} user={} amount={} created={}",
                        row.get("reference"), row.get("user_id"), row.get("amount"), row.get("created_at"));
                String ref = String.valueOf(row.get("reference"));
                if (alerted.add(ref)) {
                    alertAdmins(ref, row.get("amount"));
                }
            }
        } catch (Exception e) {
            logger.warn("[StuckTransfer] Check skipped: {}", e.getMessage());
        }
    }

    private void alertAdmins(String reference, Object amount) {
        BigDecimal value = amount instanceof BigDecimal b ? b.abs() : BigDecimal.ZERO;
        String message = String.format(
                "A transfer of ₦%,.2f is still pending after 15 minutes (ref %s). The money is held. "
                        + "Check with the bank, then complete or refund it.", value, reference);
        List<User> admins = userRepository.findByRole(Role.ADMIN);
        for (User admin : admins) {
            try {
                notificationService.sendNotification(admin.getId().toString(), message,
                        NotificationType.ADMIN_STUCK_TRANSFER);
            } catch (Exception e) {
                logger.warn("[StuckTransfer] Could not alert admin {}: {}", admin.getId(), e.getMessage());
            }
        }
    }
}
