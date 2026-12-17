package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.WaitingPlan;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface WaitingPlanRepository extends JpaRepository<WaitingPlan, Long> {

    Optional<WaitingPlan> findFirstByUserIdAndStatusOrderByCreatedAtDesc(Long userId, String status);

    List<WaitingPlan> findByUserIdAndStatus(Long userId, String status);

    Optional<WaitingPlan> findFirstByUserIdAndStatusNotOrderByCreatedAtDesc(Long userId, String status);

    List<WaitingPlan> findTop200ByStatusOrderByCreatedAtAsc(String status);

    List<WaitingPlan> findByStatusAndClaimedAtBefore(String status, LocalDateTime before);

    /** Only one checker may start a plan: WAITING -> STARTING succeeds once. */
    @Modifying(clearAutomatically = true)
    @Transactional
    @Query("UPDATE WaitingPlan p SET p.status = 'STARTING', p.claimedAt = :now, p.updatedAt = :now "
            + "WHERE p.id = :id AND p.status = 'WAITING'")
    int claim(@Param("id") Long id, @Param("now") LocalDateTime now);
}
