package com.flavors.support;

import com.flavors.contracts.events.v1.PaymentEscrowRefundedV1;
import com.flavors.platform.messaging.testing.InProcessBus;
import com.flavors.platform.outbox.OutboxWriter;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A test stand-in for payment's side of a refund (EEC-55).
 *
 * <p>Campaign sends {@code RefundEscrowV1} and expects {@code PaymentEscrowRefundedV1} back (the contracts of P2b). The
 * payment handler that executes the refund is wired by the admin-removal story (EEC-57, pull request 60) and is not on
 * develop: develop's payment answers every refund with {@code command-rejected(REFUND_NOT_IMPLEMENTED)}. So a test that
 * needs the money half of a cancellation does what payment would do, by the contract: it takes the refund commands out
 * of the outbox (so the not-yet-implemented handler does not reject them), reads each one, and writes the confirmation
 * event with the command's reason and amount, as payment would after it refunded the held escrow.
 *
 * <p>What this does NOT test: payment's refund execution and the escrow turning {@code REFUNDED}. That is covered by the
 * tests of the payment-side story. When that handler is on develop, a test can drop this class and drain the bus.
 */
public final class PaymentRefundStandIn {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OutboxWriter outbox;
    private final InProcessBus bus;

    public PaymentRefundStandIn(JdbcTemplate jdbc, TransactionTemplate tx, OutboxWriter outbox, InProcessBus bus) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.outbox = outbox;
        this.bus = bus;
    }

    /**
     * Plays payment for every {@code RefundEscrow} command of the campaign that is still unpublished, then drains the bus.
     *
     * @return the number of refunds confirmed
     */
    public int refund(long campaignId, long escrowId) {
        List<RefundCommand> commands = tx.execute(status -> {
            List<RefundCommand> rows = jdbc.query("""
                    SELECT payload->>'reason', (payload->>'amountCents')::bigint FROM outbox
                    WHERE type = 'payment.cmd.refund-escrow' AND payload->>'campaignId' = ? AND published_at IS NULL
                    ORDER BY seq
                    """, (rs, i) -> new RefundCommand(rs.getString(1), rs.getLong(2)), Long.toString(campaignId));
            jdbc.update("UPDATE outbox SET published_at = now() WHERE type = 'payment.cmd.refund-escrow' "
                    + "AND payload->>'campaignId' = ? AND published_at IS NULL", Long.toString(campaignId));
            return rows;
        });
        tx.executeWithoutResult(status -> {
            for (RefundCommand command : commands) {
                outbox.write(PaymentEscrowRefundedV1.TYPE, PaymentEscrowRefundedV1.VERSION, "escrow_payment",
                        Long.toString(escrowId), null, new PaymentEscrowRefundedV1(campaignId, escrowId,
                                command.amountCents(), command.reason(), Instant.now()));
            }
        });
        bus.drain();
        return commands.size();
    }

    private record RefundCommand(String reason, long amountCents) {
    }
}
