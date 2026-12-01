package com.flavors.campaign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.TestcontainersConfiguration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "flavors.payment.deadline-expiration-cron=-")
class CampaignJobLockIT {
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void excludesTheSameTimerAcrossReplicasAndReleasesTheLockEvenOnFailure(boolean timerB) throws Exception {
        var firstReplica = new CampaignJobLock(dataSource);
        var secondReplica = new CampaignJobLock(dataSource);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var runs = new AtomicInteger();
        Runnable first = timer(timerB, firstReplica, () -> {
            started.countDown();
            try {
                assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            throw new IllegalStateException("job failed");
        });
        Runnable second = timer(timerB, secondReplica, runs::incrementAndGet);
        Runnable otherTimer = timer(!timerB, secondReplica, runs::incrementAndGet);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var running = executor.submit(first);
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(heldLocks(timerB ? CampaignJobLock.PAYMENT_DEADLINE : CampaignJobLock.RELEASE_DEADLINE))
                        .isOne();
                second.run();
                assertThat(runs).hasValue(0);
                otherTimer.run();
                assertThat(runs).hasValue(1);
                assertThat(heldLocks(timerB ? CampaignJobLock.RELEASE_DEADLINE : CampaignJobLock.PAYMENT_DEADLINE))
                        .isZero();
            } finally {
                finish.countDown();
            }
            assertThatThrownBy(() -> running.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasRootCauseMessage("job failed");
        }
        long key = timerB ? CampaignJobLock.PAYMENT_DEADLINE : CampaignJobLock.RELEASE_DEADLINE;
        assertThat(heldLocks(key)).isZero();
        second.run();
        assertThat(runs).hasValue(2);
        assertThat(heldLocks(key)).isZero();
    }

    private static Runnable timer(boolean timerB, CampaignJobLock lock, Runnable work) {
        IntSupplier batch = () -> {
            work.run();
            return 0;
        };
        return timerB
                ? new PaymentDeadlineExpirationJob(batch::getAsInt, lock)::expireOverduePayments
                : new EscrowReleaseDeadlineJob(batch::getAsInt, lock)::authorizeOverdueReleases;
    }

    private int heldLocks(long key) {
        return jdbc.queryForObject("""
                select count(*) from pg_locks
                where locktype = 'advisory' and objsubid = 1 and granted
                  and ((classid::bigint << 32) | objid::bigint) = ?
                """, Integer.class, key);
    }
}
