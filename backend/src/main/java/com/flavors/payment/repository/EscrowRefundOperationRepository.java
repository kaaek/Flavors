package com.flavors.payment.repository;

import com.flavors.payment.entity.EscrowRefundOperation;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EscrowRefundOperationRepository extends JpaRepository<EscrowRefundOperation, Long> {

    List<EscrowRefundOperation> findByEscrowId(Long escrowId);

    boolean existsByEscrowIdAndReason(Long escrowId, String reason);
    boolean existsByEscrowIdAndReasonNot(Long escrowId, String reason);
    Optional<EscrowRefundOperation> findByEscrowIdAndReasonAndStatus(Long escrowId, String reason, String status);
    boolean existsByEscrowIdAndReasonAndStatus(Long escrowId, String reason, String status);

    @Query("select o.escrowId from EscrowRefundOperation o where o.id = :id")
    Optional<Long> findEscrowId(@Param("id") long id);

    Optional<EscrowRefundOperation> findByChargeTransactionId(Long chargeTransactionId);

    /** After the escrow row is locked: payment's lock order is escrow, then operations, then transactions. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from EscrowRefundOperation o where o.id = :id")
    Optional<EscrowRefundOperation> findByIdForUpdate(@Param("id") Long id);

    /** Refunds decided but not confirmed, whose next attempt is due. A snapshot: each is re-checked under its lock. */
    @Query("""
            select o.id from EscrowRefundOperation o
            where o.status = 'AUTHORIZED' and (o.nextAttemptAt is null or o.nextAttemptAt <= :now)
            order by coalesce(o.nextAttemptAt, o.authorizedAt), o.id
            """)
    List<Long> findDueIds(@Param("now") Instant now, Pageable pageable);
}
