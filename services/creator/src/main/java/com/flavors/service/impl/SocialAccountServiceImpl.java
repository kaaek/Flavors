package com.flavors.service.impl;

import com.flavors.dto.SocialAccountResponse;
import com.flavors.entity.SocialAccount;
import com.flavors.entity.SocialPostMetric;
import com.flavors.enums.SocialAccountStatus;
import com.flavors.exception.CreatorProfileMissingException;
import com.flavors.exception.SocialAccountNotFoundException;
import com.flavors.exception.SocialAccountRemovalNotAllowedException;
import com.flavors.exception.SocialAccountTakenException;
import com.flavors.exception.SocialConnectionUnavailableException;
import com.flavors.exception.SocialPlatformException;
import com.flavors.exception.SocialTokenInvalidException;
import com.flavors.mapper.SocialAccountMapper;
import com.flavors.repository.CreatorProfileRepository;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.repository.SocialAccountTokenRepository;
import com.flavors.repository.SocialPostMetricRepository;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.service.InstagramClient;
import com.flavors.service.SocialAccountService;
import com.flavors.util.TokenCipher;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Transactional
class SocialAccountServiceImpl implements SocialAccountService {

    /** The largest value the engagement_rate column (numeric(7, 2)) can hold. */
    private static final BigDecimal MAX_RATE = new BigDecimal("99999.99");

    private final SocialAccountRepository accounts;
    private final SocialAccountTokenRepository tokens;
    private final SocialPostMetricRepository postMetrics;
    private final CreatorProfileRepository profiles;
    private final InstagramClient instagram;
    private final TokenCipher cipher;
    private final SocialAccountMapper mapper;
    private final AuditLogger auditLogger;
    private final TransactionTemplate tx;

    SocialAccountServiceImpl(SocialAccountRepository accounts, SocialAccountTokenRepository tokens,
                             SocialPostMetricRepository postMetrics, CreatorProfileRepository profiles,
                             InstagramClient instagram, TokenCipher cipher, SocialAccountMapper mapper,
                             AuditLogger auditLogger, PlatformTransactionManager transactionManager) {
        this.accounts = accounts;
        this.tokens = tokens;
        this.postMetrics = postMetrics;
        this.profiles = profiles;
        this.instagram = instagram;
        this.cipher = cipher;
        this.mapper = mapper;
        this.auditLogger = auditLogger;
        this.tx = new TransactionTemplate(transactionManager);
    }

    @Override
    @Transactional(readOnly = true)
    public String instagramAuthorizationUrl(long creatorId, String state) {
        requireReady();
        requireProfile(creatorId);
        return instagram.authorizationUrl(state);
    }

    @Override
    public SocialAccountResponse connectInstagram(long creatorId, String code) {
        requireReady();
        requireProfile(creatorId);

        // Every call to Instagram happens before anything is saved, so a failure saves nothing (EX-F19.4.1).
        String token = instagram.exchangeCode(code);
        // She picks one account on Meta's page; if a token ever covers several, the first is the one we connect.
        InstagramClient.AccountRef shared = instagram.assignedAccounts(token).stream().findFirst()
                .orElseThrow(() -> new SocialPlatformException("No Instagram account was shared."));
        InstagramClient.Snapshot snapshot = instagram.fetchSnapshot(token, shared.id());

        Optional<SocialAccount> existing =
                accounts.findByPlatformAndExternalId(InstagramClient.PLATFORM, snapshot.externalId());
        if (existing.isPresent() && !existing.get().getCreatorId().equals(creatorId)) {
            throw new SocialAccountTakenException();
        }
        // Flushed now: the token is written with plain SQL, so the row must already exist. A reconnect takes the
        // account lock, so a pull that started with the old token can't write its result over the new connection.
        Optional<SocialAccount> reconnecting = existing.isPresent()
                ? accounts.lockById(existing.get().getId())
                : Optional.empty();
        SocialAccount account = reconnecting.orElseGet(
                () -> accounts.saveAndFlush(new SocialAccount(creatorId, InstagramClient.PLATFORM, snapshot.externalId())));

        storeFigures(account, snapshot, Instant.now());
        tokens.store(account.getId(), cipher.encrypt(token));

        auditLogger.record(reconnecting.isPresent() ? "SOCIAL_ACCOUNT_RECONNECTED" : "SOCIAL_ACCOUNT_CONNECTED",
                "social_account", account.getId(),
                Map.of("platform", InstagramClient.PLATFORM, "followers", snapshot.followers()));
        return mapper.toResponse(account);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SocialAccountResponse> myAccounts(long creatorId) {
        return accounts.findByCreatorId(creatorId).stream().map(mapper::toResponse).toList();
    }

    @Override
    public void disconnect(long creatorId, long accountId) {
        SocialAccount account = lockOwned(creatorId, accountId);
        account.markNeedsReconnection();
        tokens.clear(account.getId());
        auditLogger.record("SOCIAL_ACCOUNT_DISCONNECTED", "social_account", account.getId());
    }

    /**
     * Refused (409) unless the account is still 'Needs reconnection' and has no campaign results. The account is
     * locked before anything is read, so the status checked is the committed one: a reconnect that committed a
     * moment ago is seen, and the account is kept.
     *
     * <p>Invariant: any writer that links a post to a campaign ({@code SocialPostMetric.campaignId}) must take
     * {@code accounts.lockById} for that account first. The campaign check below and the delete after it are two
     * statements; without that lock, a link committed in between would be deleted silently.
     */
    @Override
    public void remove(long creatorId, long accountId) {
        // Locked like disconnect, which serializes this against the pull's write. A pull still running is not
        // waited for; its write then finds the account gone.
        SocialAccount account = lockOwned(creatorId, accountId);
        if (account.getStatus() != SocialAccountStatus.NEEDS_RECONNECTION) {
            throw new SocialAccountRemovalNotAllowedException("Disconnect this account before removing it.");
        }
        if (postMetrics.existsBySocialAccountIdAndCampaignIdIsNotNull(account.getId())) {
            throw new SocialAccountRemovalNotAllowedException(
                    "This account has results from campaigns, so it cannot be removed.");
        }
        // The figures first: they point to the account. The token column goes with the row.
        postMetrics.deleteBySocialAccountId(account.getId());
        postMetrics.flush();
        accounts.delete(account);
        auditLogger.record("SOCIAL_ACCOUNT_REMOVED", "social_account", account.getId());
    }

    /**
     * Not one big transaction: a pull makes many slow calls to Instagram, and a transaction would hold a database
     * connection for all of them. So it is read (short transaction), pull (none), write (short transaction).
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean refresh(long accountId) {
        record Stored(String externalId, Optional<byte[]> token) {
        }
        Stored read = tx.execute(status -> {
            SocialAccount account = accounts.findById(accountId).orElseThrow(SocialAccountNotFoundException::new);
            return new Stored(account.getExternalId(), tokens.find(accountId));
        });
        Optional<byte[]> stored = read.token();

        if (stored.isEmpty() || !cipher.isConfigured()) {
            return flagIfUnchanged(accountId, stored, "no token");
        }
        String token;
        try {
            token = cipher.decrypt(stored.get());
        } catch (IllegalStateException e) {
            // Wrong key or changed bytes: the token can't be used, so she must reconnect.
            return flagIfUnchanged(accountId, stored, "token unreadable");
        }
        // The token never expires (system-user token), so there is nothing to renew: it only stops working if she
        // removes the app from her business or moves the account, and then she must reconnect.
        InstagramClient.Snapshot snapshot;
        try {
            snapshot = instagram.fetchSnapshot(token, read.externalId());
        } catch (SocialTokenInvalidException e) {
            return flagIfUnchanged(accountId, stored, "token revoked or expired");
        } catch (SocialPlatformException e) {
            return flagIfUnchanged(accountId, stored, "pull failed");
        }
        return writeIfUnchanged(accountId, stored, account -> storeFigures(account, snapshot, Instant.now()));
    }

    /** Records a failed pull, unless the token changed while the pull ran. Always returns false. */
    private boolean flagIfUnchanged(long accountId, Optional<byte[]> tokenUsed, String reason) {
        writeIfUnchanged(accountId, tokenUsed, account -> flag(account, reason));
        return false;
    }

    /**
     * The pull ran without a transaction, so the creator may have disconnected (token cleared) or reconnected
     * (new token) meanwhile. Then this result is stale: writing it would undo her disconnect, or flag a fresh
     * connection. Returns true only if the change was written.
     */
    private boolean writeIfUnchanged(long accountId, Optional<byte[]> tokenUsed, Consumer<SocialAccount> change) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            // Locked first: a disconnect that is committing right now finishes before the token is compared.
            SocialAccount account = accounts.lockById(accountId).orElseThrow(SocialAccountNotFoundException::new);
            Optional<byte[]> current = tokens.find(accountId);
            boolean same = current.isPresent() == tokenUsed.isPresent()
                    && (current.isEmpty() || Arrays.equals(current.get(), tokenUsed.get()));
            if (!same) {
                return false;
            }
            change.accept(account);
            return true;
        }));
    }

    /**
     * Average interactions (likes + comments + shares) per recent post, as a percentage of followers, rounded
     * to 2 decimals. Null when it can't be worked out (no followers or no posts yet).
     */
    static BigDecimal engagementRate(long followers, List<InstagramClient.PostFigures> posts) {
        if (followers <= 0 || posts.isEmpty()) {
            return null;
        }
        long interactions = posts.stream().mapToLong(p -> p.likes() + p.comments() + p.shares()).sum();
        BigDecimal rate = BigDecimal.valueOf(interactions)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(followers).multiply(BigDecimal.valueOf(posts.size())), 2, RoundingMode.HALF_UP);
        return rate.min(MAX_RATE);
    }

    /** The account's figures, and one row per post, overwritten by each pull (FR-F19.15, FR-F1.2). */
    private void storeFigures(SocialAccount account, InstagramClient.Snapshot snapshot, Instant pulledAt) {
        account.recordPull(snapshot.followers(), engagementRate(snapshot.followers(), snapshot.posts()), pulledAt);
        for (InstagramClient.PostFigures post : snapshot.posts()) {
            SocialPostMetric metric = postMetrics
                    .findBySocialAccountIdAndExternalPostId(account.getId(), post.externalPostId())
                    .orElseGet(() -> new SocialPostMetric(account.getId(), post.externalPostId()));
            metric.record(post.views(), post.likes(), post.comments(), post.shares(), pulledAt);
            postMetrics.save(metric);
        }
    }

    /** Keeps the last figures and their time; audited once, when the account changes to 'Needs reconnection'. */
    private void flag(SocialAccount account, String reason) {
        if (account.getStatus() != SocialAccountStatus.NEEDS_RECONNECTION) {
            account.markNeedsReconnection();
            auditLogger.record("SOCIAL_ACCOUNT_NEEDS_RECONNECTION", "social_account", account.getId(),
                    Map.of("reason", reason));
        }
    }

    /**
     * The creator's own account, locked. Lock first and check the owner on the locked row: a plain load before the
     * lock could return a status that a concurrent commit has already changed. Someone else's account is "not found".
     */
    private SocialAccount lockOwned(long creatorId, long accountId) {
        return accounts.lockById(accountId)
                .filter(a -> a.getCreatorId().equals(creatorId))
                .orElseThrow(SocialAccountNotFoundException::new);
    }

    private void requireReady() {
        if (!instagram.isConfigured() || !cipher.isConfigured()) {
            throw new SocialConnectionUnavailableException();
        }
    }

    private void requireProfile(long creatorId) {
        if (!profiles.existsById(creatorId)) {
            throw new CreatorProfileMissingException();
        }
    }
}
