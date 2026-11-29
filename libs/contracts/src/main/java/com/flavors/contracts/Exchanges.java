package com.flavors.contracts;

/**
 * The RabbitMQ exchanges every service shares (money-flow design section 3.4).
 *
 * <ul>
 *   <li>{@link #EVENTS}: topic. Facts that already happened. The routing key is the event type, for example
 *       {@code payment.escrow-held}.</li>
 *   <li>{@link #COMMANDS}: topic. Requests to the one service that executes them. The routing key is the command type,
 *       {@code <target>.cmd.<name>}, for example {@code payment.cmd.authorize-release}. A message whose type contains
 *       {@link #COMMAND_MARKER} is published here by the outbox relay, every other type to {@link #EVENTS}.</li>
 *   <li>{@link #RETRY}: direct. Parks a message in a TTL queue and lets it come back later (retry with backoff).</li>
 *   <li>{@link #DEAD_LETTER}: direct. Where a message ends after its attempts ran out; one {@code <queue>.dlq} per queue.</li>
 * </ul>
 */
public final class Exchanges {

    public static final String EVENTS = "flavors.events";
    public static final String COMMANDS = "flavors.commands";
    public static final String RETRY = "flavors.retry";
    public static final String DEAD_LETTER = "flavors.dlx";

    /** A type containing this is a command: {@code payment.cmd.freeze-escrow}. */
    public static final String COMMAND_MARKER = ".cmd.";

    private Exchanges() {
    }

    /** The exchange a message of this type is published to. */
    public static String forType(String type) {
        return type.contains(COMMAND_MARKER) ? COMMANDS : EVENTS;
    }
}
