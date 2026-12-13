package com.moniewise.moniewise_backend.dto.request;

import lombok.Data;
import lombok.ToString;
import java.math.BigDecimal;

@Data
public class P2PTransferRequest {
    private Long sourceEnvelopeId;
    private String recipientIdentity; // Can be Email OR Phone
    private BigDecimal amount;
    private String note; // Optional description
    private String withdrawalReason; // New Field
    @ToString.Exclude // never in a log
    private String transactionPin;
}
