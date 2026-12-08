package com.moniewise.moniewise_backend.dto.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Everything the Withdraw screen needs, in one call: each envelope in the
 * user's active budgets with what can leave it right now, and the next
 * scheduled budget for people who have none running yet.
 */
public record WithdrawableEnvelopesResponse(
        List<Item> envelopes,
        Upcoming upcomingBudget
) {
    /**
     * @param available what can be sent to a bank now, by the same rules the
     *                  transfer itself checks
     * @param opensAt   when money next opens, if nothing is available now
     * @param autoTransfer auto-transfer is on, so manual transfers are off
     */
    public record Item(
            Long id,
            String name,
            String type,
            Long budgetId,
            String budgetName,
            LocalDate budgetStart,
            LocalDate budgetEnd,
            BigDecimal available,
            BigDecimal total,
            LocalDateTime opensAt,
            boolean autoTransfer
    ) {}

    public record Upcoming(Long id, String name, LocalDate startDate) {}
}
