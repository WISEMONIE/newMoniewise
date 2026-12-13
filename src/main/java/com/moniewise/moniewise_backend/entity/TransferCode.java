package com.moniewise.moniewise_backend.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Index;
import javax.persistence.Table;
import javax.persistence.UniqueConstraint;
import java.time.LocalDateTime;

/**
 * The app's own code for one transfer, or for one move of money inside the app. Two requests with the
 * same code are the same one.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "transfer_codes",
        uniqueConstraints = @UniqueConstraint(name = "uq_transfer_codes_user_code", columnNames = {"user_id", "code"}),
        indexes = @Index(name = "idx_transfer_codes_recent", columnList = "user_id, details, created_at"))
public class TransferCode {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(nullable = false, length = 64)
    private String code;

    /** A fingerprint of the transfer. Empty when the code was closed before any transfer arrived. */
    @Column(length = 64)
    private String details;

    /** The transaction_logs row that says what happened. Its reference can change, its id cannot. */
    @Column(name = "log_id")
    private Long logId;

    /** The app gave up on this code before the transfer reached us, so it must never be sent. */
    @Column(nullable = false)
    private boolean closed;

    /** Money that moved inside the app. No bank is asked, so it is finished once this row is saved. */
    @Column(nullable = false)
    private boolean done;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
