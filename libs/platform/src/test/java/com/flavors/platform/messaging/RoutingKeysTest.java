package com.flavors.platform.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RoutingKeysTest {

    @Test
    void starMatchesOneWordAndHashMatchesAnyNumber() {
        assertThat(RoutingKeys.matches("payment.cmd.*", "payment.cmd.freeze-escrow")).isTrue();
        assertThat(RoutingKeys.matches("payment.cmd.*", "payment.cmd.a.b")).isFalse();
        assertThat(RoutingKeys.matches("payment.#", "payment.escrow-held")).isTrue();
        assertThat(RoutingKeys.matches("payment.#", "payment")).isTrue();
        assertThat(RoutingKeys.matches("payment.#", "campaign.activated")).isFalse();
        assertThat(RoutingKeys.matches("campaign.activated", "campaign.activated")).isTrue();
        assertThat(RoutingKeys.matches("campaign.proof-*", "campaign.proof-submission-accepted")).isFalse();
    }
}
