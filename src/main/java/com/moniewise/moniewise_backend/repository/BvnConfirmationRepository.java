package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.BvnConfirmation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

public interface BvnConfirmationRepository extends JpaRepository<BvnConfirmation, Long> {

    @Modifying
    @Transactional
    @Query("DELETE FROM BvnConfirmation c WHERE c.userId = :userId")
    int removeForUser(@Param("userId") Long userId);

    @Modifying
    @Transactional
    @Query("DELETE FROM BvnConfirmation c WHERE c.userId = :userId AND c.confirmationId = :confirmationId")
    int remove(@Param("userId") Long userId, @Param("confirmationId") String confirmationId);

    @Modifying
    @Transactional
    @Query("DELETE FROM BvnConfirmation c WHERE c.createdAt < :before")
    int removeOlderThan(@Param("before") LocalDateTime before);
}
