package com.flavors.payment.repository;

import com.flavors.payment.entity.EscrowPayment;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EscrowPaymentRepository extends JpaRepository<EscrowPayment, Long> {

    String READ_SNAPSHOT = """
            select new com.flavors.payment.repository.EscrowReadSnapshot(e, p, r, s, t.status)
            from EscrowPayment e
            left join EscrowReleaseOperation p on p.escrowId = e.id
            left join EscrowDisputeSettlement s on s.escrowId = e.id
            left join EscrowRefundOperation r on r.escrowId = e.id and r.id = (
                select max(op.id) from EscrowRefundOperation op
                where op.escrowId = e.id and op.reason <> 'NOT_HELD_RETURN')
            left join PaymentTransaction t on t.escrowId = e.id and t.providerRef = e.providerPaymentId
                and t.type = 'CHARGE'
            """;

    @Query(READ_SNAPSHOT + " where e.campaignId = :campaignId")
    Optional<EscrowReadSnapshot> readByCampaignId(@Param("campaignId") long campaignId);

    @Query(READ_SNAPSHOT + " where e.creatorId = :creatorId and e.campaignId in :campaignIds")
    List<EscrowReadSnapshot> readForCreator(@Param("creatorId") long creatorId,
                                           @Param("campaignIds") Collection<Long> campaignIds);

    /** The campaign has at most one escrow (campaign_id is unique, V5). */
    Optional<EscrowPayment> findByCampaignId(Long campaignId);

    @Query("""
            select e.campaignId from EscrowPayment e
            where (:beforeId is null or e.campaignId < :beforeId)
            order by e.campaignId desc
            """)
    List<Long> findMonitoringCampaignIds(@Param("beforeId") Long beforeId, Pageable limit);

    long countByCampaignIdIn(List<Long> campaignIds);

    /**
     * The escrow row, locked until the transaction ends. Payment's own lock (EEC-95 P2b): it serializes every change to
     * one escrow, in the order escrow, then release operation, then payment transaction. Payment never takes the
     * campaign's lock any more.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from EscrowPayment e where e.id = :id")
    Optional<EscrowPayment> findByIdForUpdate(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from EscrowPayment e where e.campaignId = :campaignId")
    Optional<EscrowPayment> findByCampaignIdForUpdate(@Param("campaignId") Long campaignId);

    /**
     * Takes a transaction-scoped advisory lock for one campaign's payments. The first Pay click creates the escrow row, so
     * there is nothing to lock yet; this makes two first clicks take turns (the campaign row lock used to).
     */
    @Query(value = "select cast(1 as integer) from (select pg_advisory_xact_lock(:key)) as locked", nativeQuery = true)
    int lockPaymentsOfCampaign(@Param("key") long key);
}
