package com.moniewise.moniewise_backend.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.time.LocalDateTime;

/** A checked BVN waiting for the customer to answer "Is this you?". One per customer. */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "bvn_confirmations")
public class BvnConfirmation {

    @Id
    @Column(name = "user_id")
    private Long userId;

    /** Names the exact person shown on screen, so "Yes" can never confirm someone else. */
    @Column(name = "confirmation_id", nullable = false, length = 36)
    private String confirmationId;

    @Column(nullable = false, length = 11)
    private String bvn;

    /** The provider's answer as JSON, saved to the KYC profile on "Yes". */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String identity;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
