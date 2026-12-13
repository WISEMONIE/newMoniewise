package com.moniewise.moniewise_backend.repository;

import com.moniewise.moniewise_backend.entity.TransferCode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface TransferCodeRepository extends JpaRepository<TransferCode, Long> {

    Optional<TransferCode> findByUserIdAndCode(Long userId, String code);

    List<TransferCode> findByUserIdAndDetailsAndClosedFalseAndCreatedAtAfterOrderByIdDesc(
            Long userId, String details, LocalDateTime after);

    /**
     * Takes the code for this person. 1 when it was free, 0 when somebody already has it. When another
     * request is taking the same code right now, Postgres makes this one wait until that one is done.
     */
    @Modifying
    @Query(value = """
            INSERT INTO transfer_codes (user_id, code, details, closed, done, created_at)
            VALUES (:userId, :code, :details, FALSE, :done, :at)
            ON CONFLICT (user_id, code) DO NOTHING
            """, nativeQuery = true)
    int take(@Param("userId") Long userId, @Param("code") String code, @Param("details") String details,
             @Param("done") boolean done, @Param("at") LocalDateTime at);

    /** Closes a code no transfer has taken yet. Does nothing when one has. */
    @Modifying
    @Query(value = """
            INSERT INTO transfer_codes (user_id, code, closed, done, created_at)
            VALUES (:userId, :code, TRUE, FALSE, :at)
            ON CONFLICT (user_id, code) DO NOTHING
            """, nativeQuery = true)
    int closeUnused(@Param("userId") Long userId, @Param("code") String code, @Param("at") LocalDateTime at);

    @Modifying
    @Query("UPDATE TransferCode c SET c.logId = :logId WHERE c.userId = :userId AND c.code = :code")
    void link(@Param("userId") Long userId, @Param("code") String code, @Param("logId") Long logId);
}
