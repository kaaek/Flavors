package com.flavors.campaign.service.impl;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

@Component
class CampaignJobLock {
    // Negative: EscrowPaymentRepository.lockPaymentsOfCampaign uses the (positive) campaign id as its advisory key.
    static final long PAYMENT_DEADLINE = -37_002L;
    static final long RELEASE_DEADLINE = -37_003L;
    static final long ESCROW_CONSISTENCY = -37_004L;

    private final DataSource dataSource;

    CampaignJobLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    void run(long key, Runnable job) {
        // As in SocialRefreshJob, keep a separate transaction open solely to hold the advisory lock.
        // Job work uses Spring's own connections and retains its per-campaign transaction boundaries.
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                boolean acquired;
                try (var statement = connection.prepareStatement("select pg_try_advisory_xact_lock(?)")) {
                    statement.setLong(1, key);
                    try (var row = statement.executeQuery()) {
                        acquired = row.next() && row.getBoolean(1);
                    }
                }
                if (acquired) {
                    job.run();
                }
            } finally {
                connection.rollback();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Campaign job lock failed for key " + key, e);
        }
    }
}
