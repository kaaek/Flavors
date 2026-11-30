package com.flavors.service.impl;

import com.flavors.contracts.events.v1.UserSessionsRevokedV1;
import com.flavors.identity.token.RefreshTokens;
import com.flavors.platform.outbox.OutboxWriter;
import com.flavors.platform.revocation.RevocationDenyList;
import com.flavors.service.UserSessionService;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class UserSessionServiceImpl implements UserSessionService {

    private final RefreshTokens refreshTokens;
    private final RevocationDenyList denyList;
    private final OutboxWriter outbox;
    private final Clock clock;

    public UserSessionServiceImpl(RefreshTokens refreshTokens, RevocationDenyList denyList, OutboxWriter outbox,
                                  Clock clock) {
        this.refreshTokens = refreshTokens;
        this.denyList = denyList;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void revokeAll(long userId, String reason) {
        Instant now = clock.instant();
        refreshTokens.revokeAll(userId);
        outbox.write(UserSessionsRevokedV1.TYPE, UserSessionsRevokedV1.VERSION, "user", String.valueOf(userId),
                null, new UserSessionsRevokedV1(userId, now, reason));
        // Identity refuses old access tokens once the change is durable, without waiting for the broker.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                denyList.revokeSessions(userId, now);
            }
        });
    }
}
