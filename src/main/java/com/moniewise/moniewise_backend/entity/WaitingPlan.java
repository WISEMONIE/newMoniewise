package com.moniewise.moniewise_backend.entity;

import com.vladmihalcea.hibernate.type.json.JsonBinaryType;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Type;
import org.hibernate.annotations.TypeDef;

import javax.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/** A plan saved before the money is in the wallet. See WaitingPlanService. */
@Entity
@Getter
@Setter
@NoArgsConstructor
@Table(name = "waiting_plans")
@TypeDef(name = "jsonb", typeClass = JsonBinaryType.class)
public class WaitingPlan {

    public static final String WAITING = "WAITING";
    public static final String STARTING = "STARTING";
    public static final String STARTED = "STARTED";
    public static final String CANCELLED = "CANCELLED";
    public static final String FAILED = "FAILED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** The BudgetRequest, as the app sent it. */
    @Type(type = "jsonb")
    @Column(name = "request", columnDefinition = "jsonb", nullable = false)
    @Convert(disableConversion = true)
    private Map<String, Object> request;

    @Column(name = "total_needed", nullable = false, precision = 19, scale = 2)
    private BigDecimal totalNeeded;

    @Column(nullable = false, length = 20)
    private String status = WAITING;

    @Column(name = "started_budget_id")
    private Long startedBudgetId;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "reminded_at")
    private LocalDateTime remindedAt;

    @Column(name = "claimed_at")
    private LocalDateTime claimedAt;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
