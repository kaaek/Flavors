package com.flavors.contracts.commands.v1;

/**
 * Campaign to payment (saga S1b): the payment window is over (Timer B, a cancel or an admin removal before payment).
 * Payment closes its unfinished charge attempts; a charge that is paid later is not held (it is refused at activation).
 *
 * @param reason          {@code TIMER_B}, {@code CANCELLED} or {@code REMOVED}
 * @param campaignVersion the campaign's {@code state_version} after the change
 */
public record ClosePaymentWindowV1(long campaignId, String reason, long campaignVersion) {

    public static final String TYPE = "payment.cmd.close-payment-window";
    public static final int VERSION = 1;
}
