package com.flavors.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class MessageIdsTest {

    @Test
    void aCommandIdIsTheSameEveryTimeAndDiffersByCampaignTypeAndVersion() {
        UUID id = MessageIds.commandId(7, "payment.cmd.authorize-release", 3);

        assertEquals(id, MessageIds.commandId(7, "payment.cmd.authorize-release", 3));
        assertNotEquals(id, MessageIds.commandId(8, "payment.cmd.authorize-release", 3));
        assertNotEquals(id, MessageIds.commandId(7, "payment.cmd.freeze-escrow", 3));
        assertNotEquals(id, MessageIds.commandId(7, "payment.cmd.authorize-release", 4));
        assertEquals(5, id.version());
        assertEquals(2, id.variant());
    }

    @Test
    void commandsGoToTheCommandsExchangeAndEverythingElseToEvents() {
        assertEquals(Exchanges.COMMANDS, Exchanges.forType("payment.cmd.freeze-escrow"));
        assertEquals(Exchanges.EVENTS, Exchanges.forType("payment.escrow-frozen"));
    }
}
