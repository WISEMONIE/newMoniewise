package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.BvnServiceWaiting;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface BvnServiceWaitingRepository extends JpaRepository<BvnServiceWaiting, Long> {

    /** Takes turns, so one BVN the service never answers for cannot hold up everyone. */
    Optional<BvnServiceWaiting> findFirstByToldAtIsNullOrderByTriedAtAsc();

    List<BvnServiceWaiting> findTop100ByToldAtIsNullOrderByCreatedAtAsc();

    List<BvnServiceWaiting> findTop100ByToldAtIsNotNullOrderByToldAtAsc();

    /** One row per person. Asking again keeps their place and takes the newest details. */
    @Modifying
    @Transactional
    @Query(value = "INSERT INTO bvn_service_waiting "
            + "(user_id, bvn, first_name, last_name, date_of_birth, created_at, tried_at, told_at, email_tries) "
            + "VALUES (:userId, :bvn, :firstName, :lastName, :dob, :now, :now, NULL, 0) "
            + "ON CONFLICT (user_id) DO UPDATE SET bvn = EXCLUDED.bvn, first_name = EXCLUDED.first_name, "
            + "last_name = EXCLUDED.last_name, date_of_birth = EXCLUDED.date_of_birth, "
            + "created_at = EXCLUDED.created_at, tried_at = EXCLUDED.tried_at, told_at = NULL, email_tries = 0",
            nativeQuery = true)
    int save(@Param("userId") Long userId, @Param("bvn") String bvn, @Param("firstName") String firstName,
             @Param("lastName") String lastName, @Param("dob") String dob, @Param("now") LocalDateTime now);

    @Modifying
    @Transactional
    @Query("UPDATE BvnServiceWaiting w SET w.triedAt = :now WHERE w.userId = :userId")
    int tried(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    /** 1 for the single caller that may tell this person. Wipes the BVN and name. */
    @Modifying
    @Transactional
    @Query("UPDATE BvnServiceWaiting w SET w.toldAt = :now, w.bvn = NULL, w.firstName = NULL, w.lastName = NULL, "
            + "w.dateOfBirth = NULL WHERE w.userId = :userId AND w.toldAt IS NULL")
    int claim(@Param("userId") Long userId, @Param("now") LocalDateTime now);

    @Modifying
    @Transactional
    @Query("UPDATE BvnServiceWaiting w SET w.emailTries = w.emailTries + 1 WHERE w.userId = :userId AND w.toldAt IS NOT NULL")
    int emailFailed(@Param("userId") Long userId);

    /** The email went out. A newer wait, saved meanwhile, is left alone. */
    @Modifying
    @Transactional
    @Query("DELETE FROM BvnServiceWaiting w WHERE w.userId = :userId AND w.toldAt IS NOT NULL")
    int finish(@Param("userId") Long userId);

    @Modifying
    @Transactional
    @Query("DELETE FROM BvnServiceWaiting w WHERE w.userId = :userId AND w.toldAt IS NULL")
    int stopWaiting(@Param("userId") Long userId);

    @Modifying
    @Transactional
    @Query("DELETE FROM BvnServiceWaiting w WHERE w.createdAt < :before")
    int removeOlderThan(@Param("before") LocalDateTime before);
}
