package com.moniewise.moniewise_backend.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Table;
import java.time.LocalDateTime;

/** Someone whose BVN could not be checked because the BVN services were down. See BvnWaitingService. */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "bvn_service_waiting")
public class BvnServiceWaiting {

    @Id
    @Column(name = "user_id")
    private Long userId;

    /** What they typed, so their own check can run again. Wiped once they are told. */
    @Column(length = 11)
    private String bvn;

    @Column(name = "first_name", length = 120)
    private String firstName;

    @Column(name = "last_name", length = 120)
    private String lastName;

    @Column(name = "date_of_birth", length = 20)
    private String dateOfBirth;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "tried_at", nullable = false)
    private LocalDateTime triedAt;

    /** Set when the notification is queued. The row stays only until the email is sent. */
    @Column(name = "told_at")
    private LocalDateTime toldAt;

    @Column(name = "email_tries", nullable = false, columnDefinition = "integer default 0")
    private int emailTries;
}
