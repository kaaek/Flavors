package com.flavors.contracts.events.v1;

/**
 * Payment: a command could not be applied and never will be (a contract violation, or a capability that does not exist
 * yet). Campaign records it for the audit trail and operations alert on it; nothing is undone.
 *
 * @param commandMessageId the rejected command's message id
 * @param commandType      its type, for example {@code payment.cmd.authorize-release}
 * @param reason           a code, for example {@code ESCROW_NOT_HELD} or {@code REFUND_NOT_IMPLEMENTED}
 */
public record PaymentCommandRejectedV1(long campaignId, String commandMessageId, String commandType, String reason) {

    public static final String TYPE = "payment.command-rejected";
    public static final int VERSION = 1;
}
