package com.flavors.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.events.v1.UserSessionsRevokedV1;
import com.flavors.contracts.events.v1.UserStatusChangedV1;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.revocation.RevocationDenyList;
import java.time.Duration;
import java.time.Instant;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The path a revocation takes between services, with a real broker: an event written to the outbox is relayed to
 * RabbitMQ and applied to the deny-list by the platform's consumer (the same consumer every service runs; here it
 * hears identity's own events). Users 9001 and 9002 do not exist: only the deny-list is under test.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {
        "flavors.platform.outbox.relay-enabled=true",
        "flavors.platform.outbox.poll-interval=200ms",
        "flavors.platform.revocation.enabled=true",
        "spring.rabbitmq.publisher-confirm-type=correlated"})
class RevocationEventsIT {

    static final RabbitMQContainer RABBIT = new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-alpine"));

    @DynamicPropertySource
    static void rabbit(DynamicPropertyRegistry registry) {
        RABBIT.start();
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
    }

    @Autowired OutboxWriter outbox;
    @Autowired RevocationDenyList denyList;
    @Autowired TransactionTemplate tx;

    @Test
    void aSessionsRevokedEventDeniesTheUsersEarlierTokens() {
        Instant revokedAt = Instant.now();
        tx.executeWithoutResult(status -> outbox.write(UserSessionsRevokedV1.TYPE, UserSessionsRevokedV1.VERSION,
                "user", "9001", null, new UserSessionsRevokedV1(9001, revokedAt, "PASSWORD_RESET")));

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(denyList.isRevoked(9001, revokedAt.minusSeconds(30))).isTrue());
        assertThat(denyList.isRevoked(9001, revokedAt.plusSeconds(30))).isFalse();
        assertThat(denyList.isRevoked(8999, revokedAt.minusSeconds(30))).isFalse();
    }

    @Test
    void aSuspensionDeniesTheSameWayButAnActivationDoesNot() {
        Instant changedAt = Instant.now();
        tx.executeWithoutResult(status -> {
            outbox.write(UserStatusChangedV1.TYPE, UserStatusChangedV1.VERSION, "user", "9002", null,
                    new UserStatusChangedV1(9002, "ACTIVE", changedAt, "active@example.com"));
            outbox.write(UserStatusChangedV1.TYPE, UserStatusChangedV1.VERSION, "user", "9003", null,
                    new UserStatusChangedV1(9003, "SUSPENDED", changedAt, "suspended@example.com"));
        });

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(denyList.isRevoked(9003, changedAt.minusSeconds(30))).isTrue());
        assertThat(denyList.isRevoked(9002, changedAt.minusSeconds(30))).isFalse();
    }
}
