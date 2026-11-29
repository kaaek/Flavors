package com.flavors.platform.messaging;

import com.flavors.contracts.EventEnvelope;

/** Handles one decoded message. Runs inside the inbox transaction: its database work commits with the inbox row. */
@FunctionalInterface
public interface EventHandler<T> {

    void handle(EventEnvelope<T> event) throws Exception;
}
