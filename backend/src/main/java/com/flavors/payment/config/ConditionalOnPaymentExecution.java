package com.flavors.payment.config;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/**
 * Marks the beans that <em>execute</em> money: the Pay, checkout, callback and payout-review routes, the escrow reads
 * served on the public URLs, the provider adapters, the command handlers and queue consumers, and the payout, refund and
 * reconciliation jobs. EEC-95 payment cutover: exactly one process owns these.
 *
 * <p>The switch is {@code flavors.payment.execution.enabled} ({@code FLAVORS_PAYMENT_EXECUTION_ENABLED}):
 * <ul>
 *   <li>{@code services/payment} runs with it on (its {@code application.yml});</li>
 *   <li>{@code backend} in the compose and Kubernetes stacks runs with it <b>off</b>, so the monolith registers none of
 *       these beans, routes, listeners or jobs. What campaign keeps is {@code com.flavors.payment.api} and its two read
 *       implementations ({@code PaymentFacadeImpl}, {@code PaymentMonitoringImpl}), and the creator payment tracking read
 *       (EEC-53: {@code CreatorPaymentController}, {@code CreatorPaymentReadService}, which reads campaign data in-process and
 *       so cannot move to the payment service yet) with the two plain objects it needs, {@code EscrowMapper} and the
 *       {@code PayoutProvider} chosen by {@code PayoutConfig} (they execute nothing). None of these is marked;</li>
 *   <li>unset it is on, so the single-process monolith (Railway, {@code ./mvnw spring-boot:run}) and the saga tests
 *       that run campaign and payment in one JVM behave as before. Setting it off is the cutover; setting it on again is
 *       the rollback (docs/EEC-95-payment-cutover-runbook.md).</li>
 * </ul>
 * Never run two processes with it on against one broker and one database unless the cutover is being rolled back: the
 * command queues are single-active-consumer, so one of them would sit idle, but each would still run the jobs.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ConditionalOnProperty(prefix = "flavors.payment.execution", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public @interface ConditionalOnPaymentExecution {
}
