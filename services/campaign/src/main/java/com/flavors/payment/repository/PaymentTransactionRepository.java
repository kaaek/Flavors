package com.flavors.payment.repository;

import com.flavors.payment.entity.PaymentTransaction;
import com.flavors.payment.enums.PaymentTransactionStatus;
import com.flavors.payment.enums.PaymentTransactionType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, Long> {

    Optional<PaymentTransaction> findByProviderRef(String providerRef);
    Optional<PaymentTransaction> findByProviderRefAndType(
        String providerRef,
        PaymentTransactionType type);
    Page<PaymentTransaction> findByEscrowIdOrderByIdDesc(Long escrowId, Pageable page);

    List<PaymentTransaction> findByEscrowIdAndTypeAndStatusOrderByIdDesc(Long escrowId, PaymentTransactionType type,
                                                                         PaymentTransactionStatus status);

    /** The campaign a payment reference belongs to. A scalar query, so the escrow row is not loaded. */
    @Query("select e.campaignId from EscrowPayment e, PaymentTransaction t "
            + "where t.escrowId = e.id and t.providerRef = :reference")
    Optional<Long> findCampaignIdByProviderRef(@Param("reference") String reference);
    @Query("""
                select e.campaignId
                from EscrowPayment e, PaymentTransaction t
                where t.escrowId = e.id
                and t.providerRef = :reference
                and t.type = com.flavors.payment.enums.PaymentTransactionType.CHARGE
                """)
        Optional<Long> findChargeCampaignIdByProviderRef(
                @Param("reference") String reference);

    @Query("select t.escrowId from PaymentTransaction t where t.id = :id and t.type = 'CHARGE'")
    Optional<Long> findChargeEscrowId(@Param("id") long id);

    /**
     * Charges the provider may have settled that payment has not applied yet: still PENDING, with a reference, created
     * before {@code before}. Payment-local since EEC-95 P2b (it used to join campaign): a campaign that closed its payment
     * window had its open charges failed by the {@code ClosePaymentWindow} command, so abandoned attempts do not pile up.
     */
    @Query("select t.providerRef from PaymentTransaction t "
            + "where t.type = com.flavors.payment.enums.PaymentTransactionType.CHARGE and t.status = :status "
            + "and t.providerRef is not null and t.createdAt <= :before and t.createdAt >= :since order by t.id")
    List<String> findReferencesToReconcile(@Param("status") PaymentTransactionStatus status,
                                           @Param("before") Instant before, @Param("since") Instant since);
}
