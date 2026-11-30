package com.flavors.payment.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.payment.api.EscrowStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

/** The cents of a decided dispute (FR-F8.5): the fee applies to the creator's share only, and no cent is created or lost. */
class EscrowDisputeSettlementTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    @Test
    void sixtyPercentOfTwoHundredDollars() {
        var settlement = new EscrowDisputeSettlement(1, 2, 60, 20_000, NOW);

        assertThat(settlement.getShareCents()).isEqualTo(12_000);
        assertThat(settlement.getFeeCents()).isEqualTo(1_800); // 15% of the share, not of the escrow
        assertThat(settlement.getCreatorNetCents()).isEqualTo(10_200);
        assertThat(settlement.getRefundedCents()).isEqualTo(8_000);
    }

    @ParameterizedTest
    @CsvSource({"20000,0,0,0,0,20000", "20000,100,20000,3000,17000,0", "333,50,167,25,142,166",
            "1,50,1,0,1,0", "1,49,0,0,0,1", "10,50,5,1,4,5", "99999999,37,37000000,5550000,31450000,62999999"})
    void everyShareSplitsTheWholeEscrowExactly(long escrow, int percent, long share, long fee, long net, long refund) {
        var settlement = new EscrowDisputeSettlement(1, 2, percent, escrow, NOW);

        assertThat(settlement.getShareCents()).isEqualTo(share);
        assertThat(settlement.getFeeCents()).isEqualTo(fee);
        assertThat(settlement.getCreatorNetCents()).isEqualTo(net);
        assertThat(settlement.getRefundedCents()).isEqualTo(refund);
        assertThat(settlement.getFeeCents() + settlement.getCreatorNetCents() + settlement.getRefundedCents())
                .isEqualTo(escrow);
    }

    @Test
    void aShareOutsideZeroToOneHundredIsRefused() {
        assertThatThrownBy(() -> new EscrowDisputeSettlement(1, 2, 101, 100, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EscrowDisputeSettlement(1, 2, -1, 100, NOW)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theEscrowSettlesFromFrozenToReleasedOrRefundedAndNeverTwice() {
        EscrowPayment split = frozen(20_000);
        split.settle(1_800, 10_200, 8_000, NOW);
        assertThat(split.getStatus()).isEqualTo(EscrowStatus.RELEASED);
        assertThat(split.getRefundedCents()).isEqualTo(8_000);
        assertThat(split.getReleasedAt()).isEqualTo(NOW);
        assertThatThrownBy(() -> split.settle(1_800, 10_200, 8_000, NOW)).isInstanceOf(IllegalStateException.class);

        EscrowPayment refunded = frozen(20_000);
        refunded.settle(0, 0, 20_000, NOW);
        assertThat(refunded.getStatus()).isEqualTo(EscrowStatus.REFUNDED);
        assertThat(refunded.getReleasedAt()).isNull();
    }

    @Test
    void theEscrowRefusesAnythingButTheWholeFrozenBalanceSplitExactly() {
        assertThatThrownBy(() -> frozen(20_000).settle(1_800, 10_200, 7_999, NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> frozen(20_000).settle(1_800, 10_200, 8_001, NOW)).isInstanceOf(IllegalStateException.class);
        EscrowPayment held = new EscrowPayment(7L, 2L, 20_000, "DEMO", NOW);
        held.hold(NOW);
        assertThatThrownBy(() -> held.settle(0, 0, 20_000, NOW)).isInstanceOf(IllegalStateException.class);
    }

    private static EscrowPayment frozen(long amount) {
        EscrowPayment escrow = new EscrowPayment(7L, 2L, amount, "DEMO", NOW);
        escrow.hold(NOW);
        escrow.freeze(NOW);
        ReflectionTestUtils.setField(escrow, "id", 1L);
        return escrow;
    }
}
