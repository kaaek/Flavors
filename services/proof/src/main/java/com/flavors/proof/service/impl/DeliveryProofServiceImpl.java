package com.flavors.proof.service.impl;

import com.flavors.proof.dto.DeliveryProofResponse;
import com.flavors.proof.dto.ProofDraftRequest;
import com.flavors.campaign.api.CampaignFacade;
import com.flavors.campaign.api.ProofCampaign;
import com.flavors.proof.entity.ProofFile;
import com.flavors.proof.entity.ProofLink;
import com.flavors.proof.entity.ProofSubmission;
import com.flavors.campaign.api.CampaignStatus;
import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.proof.enums.ProofSubmissionStatus;
import com.flavors.platform.security.Role;
import com.flavors.exception.DeliveryProofConflictException;
import com.flavors.exception.DeliveryProofNotFoundException;
import com.flavors.exception.InvalidDeliveryProofException;
import com.flavors.proof.mapper.DeliveryProofMapper;
import com.flavors.proof.repository.ProofFileRepository;
import com.flavors.proof.repository.ProofLinkRepository;
import com.flavors.proof.repository.ProofSubmissionRepository;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.proof.service.DeliveryProofService;
import com.flavors.proof.service.ProofFileContent;
import com.flavors.proof.service.ProofFileStorage;
import com.flavors.proof.service.ProofUpload;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Creator delivery proof (EEC-46). Moved from the monolith with one structural change (EEC-95 P2a): the campaign is
 * another service, so a final {@link #submit} is no longer one transaction. It commits the submission locally
 * (DRAFT to SUBMITTED), then asks campaign to accept it ({@code CampaignFacade#acceptProofSubmission}). This is an
 * INTERIM partial saga, replaced by the {@code proof.submission-submitted} outbox event (saga design S2) in P2b:
 * <ul>
 *   <li>campaign unreachable or timing out: the creator gets 503; the submission stays SUBMITTED and a resubmit replays
 *       the same call (campaign is idempotent per campaign and round);</li>
 *   <li>campaign refuses (cancelled, expired, another round): the submission is put back to DRAFT and the creator gets a
 *       409, so no SUBMITTED proof exists for a campaign that never accepted it;</li>
 *   <li>a SUBMITTED proof whose campaign still waits for it is found by {@code UnacceptedSubmissionAuditor}.</li>
 * </ul>
 * The campaign row lock the monolith held while a proof was edited is gone: the campaign status is read, not reserved.
 */
@Service
public class DeliveryProofServiceImpl implements DeliveryProofService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeliveryProofServiceImpl.class);
    private static final int MAX_FILES = 5;
    private static final int MAX_LINKS = 10;
    private static final int MAX_URL_LENGTH = 2048;
    private static final Duration REVIEW_PERIOD = Duration.ofDays(5);

    private final CampaignFacade campaigns;
    private final ProofSubmissionRepository submissions;
    private final ProofLinkRepository links;
    private final ProofFileRepository files;
    private final ProofFileStorage storage;
    private final DeliveryProofMapper mapper;
    private final AuditLogger auditLogger;
    private final TransactionOperations transactions;
    private final Clock clock;

    @Autowired
    public DeliveryProofServiceImpl(CampaignFacade campaigns, ProofSubmissionRepository submissions,
                                    ProofLinkRepository links, ProofFileRepository files,
                                    ProofFileStorage storage, DeliveryProofMapper mapper, AuditLogger auditLogger,
                                    PlatformTransactionManager transactionManager) {
        this(campaigns, submissions, links, files, storage, mapper, auditLogger,
                new TransactionTemplate(transactionManager), Clock.systemUTC());
    }

    DeliveryProofServiceImpl(CampaignFacade campaigns, ProofSubmissionRepository submissions,
                             ProofLinkRepository links, ProofFileRepository files,
                             ProofFileStorage storage, DeliveryProofMapper mapper, AuditLogger auditLogger,
                             TransactionOperations transactions, Clock clock) {
        this.campaigns = campaigns;
        this.submissions = submissions;
        this.links = links;
        this.files = files;
        this.storage = storage;
        this.mapper = mapper;
        this.auditLogger = auditLogger;
        this.transactions = transactions;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public DeliveryProofResponse getForCreator(long creatorId, long campaignId) {
        ProofCampaign campaign = creatorCampaign(creatorId, campaignId);
        return response(campaign, true);
    }

    @Override
    @Transactional
    public DeliveryProofResponse saveDraft(long creatorId, long campaignId, ProofDraftRequest request,
                                           List<ProofUpload> newFiles) {
        ProofCampaign campaign = creatorCampaign(creatorId, campaignId);
        requireEditable(campaign);
        if (awaitingAcceptance(campaign).isPresent()) {
            throw new DeliveryProofConflictException(
                    "Your proof for this round was sent and is waiting for confirmation. Send it again to retry.");
        }
        StorageChanges storageChanges = registerStorageChanges();
        ProofSubmission draft = updateDraft(campaign, request, safeUploads(newFiles), storageChanges);
        auditLogger.record("PROOF_DRAFT_SAVED", "proof_submission", draft.getId(), Map.of(
                "campaignId", campaign.id(), "round", draft.getRound()));
        return response(campaign, true);
    }

    @Override
    public DeliveryProofResponse submit(long creatorId, long campaignId, ProofDraftRequest request,
                                        List<ProofUpload> newFiles) {
        ProofCampaign campaign = creatorCampaign(creatorId, campaignId);
        Optional<ProofSubmission> awaiting = awaitingAcceptance(campaign);
        if (awaiting.isPresent()) {
            // A resubmit after a 503: the evidence is already stored and final, so only campaign's answer is missing.
            LOGGER.info("Replaying the campaign acceptance of proof submission {} (campaign {}, round {}).",
                    awaiting.get().getId(), campaign.id(), awaiting.get().getRound());
            return acceptAtCampaign(awaiting.get());
        }
        requireEditable(campaign);
        List<ProofUpload> uploads = safeUploads(newFiles);
        // Local transaction: validate and DRAFT -> SUBMITTED. The call to campaign comes after the commit.
        ProofSubmission sent;
        try {
            sent = transactions.execute(status -> sendLocally(campaign, request, uploads));
        } catch (DataIntegrityViolationException e) {
            // Another request sent this round first (one final submission per round, V5). The monolith's campaign
            // row lock turned this into the same answer.
            throw new DeliveryProofConflictException("This proof round was already sent.");
        }
        return acceptAtCampaign(sent);
    }

    private ProofSubmission sendLocally(ProofCampaign campaign, ProofDraftRequest request, List<ProofUpload> uploads) {
        StorageChanges storageChanges = registerStorageChanges();
        ProofSubmission draft = updateDraft(campaign, request, uploads, storageChanges);

        List<ProofLink> finalLinks = links.findBySubmissionIdOrderById(draft.getId());
        validateFinalLinks(finalLinks);
        // The agreement decides whether screenshots are required (FR-F5.1). When present, updateDraft already
        // checked their count, size, declared type, signature and that they decode as complete images.
        int finalFiles = files.findBySubmissionIdOrderById(draft.getId()).size();
        if (campaign.screenshotsRequired() && finalFiles == 0) {
            throw new InvalidDeliveryProofException(
                    "This campaign asks for at least one screenshot. Add one before sending the proof.");
        }
        draft.submit(clock.instant());
        submissions.saveAndFlush(draft);

        auditLogger.record("PROOF_SUBMITTED", "proof_submission", draft.getId(), Map.of(
                "campaignId", campaign.id(),
                "round", draft.getRound(),
                "links", finalLinks.size(),
                "files", finalFiles));
        return draft;
    }

    /**
     * Asks campaign to accept a committed submission. Safe to repeat: campaign answers the same for a round it already
     * accepted. On a refusal the submission goes back to DRAFT.
     */
    private DeliveryProofResponse acceptAtCampaign(ProofSubmission sent) {
        Instant submittedAt = sent.getSubmittedAt();
        try {
            ProofCampaign accepted = campaigns.acceptProofSubmission(sent.getCampaignId(), sent.getRound(),
                    submittedAt, submittedAt.plus(REVIEW_PERIOD));
            // The campaign changed (status, review deadline): the response is built from its new state.
            return response(accepted, true);
        } catch (DeliveryProofConflictException | DeliveryProofNotFoundException refused) {
            revertToDraft(sent, refused.getMessage());
            throw new DeliveryProofConflictException(
                    "The campaign no longer accepts proof for this round, so the proof was not sent. " + refused.getMessage());
        } catch (CampaignUnavailableException unavailable) {
            LOGGER.warn("Campaign did not answer for proof submission {} (campaign {}, round {}); it stays SUBMITTED "
                    + "until the creator sends it again: {}", sent.getId(), sent.getCampaignId(), sent.getRound(),
                    unavailable.getMessage());
            throw unavailable;
        }
    }

    /** Compensation: no SUBMITTED proof may exist for a campaign that refused it. Evidence is kept as a draft. */
    private void revertToDraft(ProofSubmission sent, String reason) {
        try {
            transactions.executeWithoutResult(status -> {
                ProofSubmission current = submissions.findById(sent.getId()).orElseThrow();
                if (current.getStatus() == ProofSubmissionStatus.SUBMITTED) {
                    current.reopen();
                    submissions.saveAndFlush(current);
                    auditLogger.record("PROOF_SUBMISSION_REVERTED", "proof_submission", current.getId(), Map.of(
                            "campaignId", current.getCampaignId(), "round", current.getRound(),
                            "reason", reason == null ? "" : reason));
                }
            });
        } catch (RuntimeException e) {
            // Left SUBMITTED against a campaign that refused it. Only the next resubmit (which gets the same refusal)
            // or an operator can fix it; the auditor logs it if the campaign is still waiting.
            LOGGER.error("PROOF_SUBMISSION_NOT_REVERTED: could not put submission {} of campaign {} back to a draft "
                    + "after campaign refused it ({}). Needs manual repair.", sent.getId(), sent.getCampaignId(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * The submission of the open round that is SUBMITTED here while campaign still waits for it (ACTIVE or
     * CORRECTIONS_REQUESTED at that round): the previous call to campaign failed or its answer was lost.
     */
    private Optional<ProofSubmission> awaitingAcceptance(ProofCampaign campaign) {
        if (campaign.status() != CampaignStatus.ACTIVE && campaign.status() != CampaignStatus.CORRECTIONS_REQUESTED) {
            return Optional.empty();
        }
        return submissions.findFirstByCampaignIdAndStatusOrderByRoundDesc(campaign.id(), ProofSubmissionStatus.SUBMITTED)
                .filter(found -> found.getRound() == campaign.currentProofRound());
    }

    @Override
    @Transactional(readOnly = true)
    public DeliveryProofResponse getForBrand(long brandId, long campaignId) {
        ProofCampaign campaign = campaigns.proofCampaignForBrand(brandId, campaignId);
        return response(campaign, false);
    }

    @Override
    @Transactional(readOnly = true)
    public DeliveryProofResponse getForAdmin(long campaignId) {
        ProofCampaign campaign = campaigns.proofCampaign(campaignId);
        return response(campaign, false);
    }

    @Override
    @Transactional(readOnly = true)
    public ProofFileContent download(long userId, Role role, long fileId) {
        ProofFile file = files.findById(fileId).orElseThrow(DeliveryProofNotFoundException::new);
        ProofSubmission submission = submissions.findById(file.getSubmissionId())
                .orElseThrow(DeliveryProofNotFoundException::new);
        ProofCampaign campaign = campaigns.proofCampaign(submission.getCampaignId());

        boolean creatorOwns = role == Role.CREATOR && campaign.visibleToCreator(userId);
        boolean brandOwns = role == Role.BRAND && campaign.brandId().equals(userId);
        boolean admin = role == Role.ADMIN;
        boolean maySeeSubmitted = submission.getStatus() == ProofSubmissionStatus.SUBMITTED
                && (creatorOwns || brandOwns || admin);
        boolean maySeeDraft = submission.getStatus() == ProofSubmissionStatus.DRAFT && creatorOwns;
        if (!maySeeSubmitted && !maySeeDraft) {
            throw new DeliveryProofNotFoundException();
        }
        return storage.read(file.getStorageKey(), file.getContentType());
    }

    private ProofCampaign creatorCampaign(long creatorId, long campaignId) {
        return campaigns.proofCampaignForCreator(creatorId, campaignId);
    }

    private static void requireEditable(ProofCampaign campaign) {
        if (campaign.status() != CampaignStatus.ACTIVE
                && campaign.status() != CampaignStatus.CORRECTIONS_REQUESTED) {
            throw new DeliveryProofConflictException(
                    "Proof can be edited only for an active campaign or after corrections are requested.");
        }
    }

    private ProofSubmission updateDraft(ProofCampaign campaign, ProofDraftRequest request, List<ProofUpload> uploads,
                                        StorageChanges storageChanges) {
        int round = campaign.currentProofRound();
        ProofSubmission draft = submissions.findWithLockByCampaignIdAndStatus(campaign.id(), ProofSubmissionStatus.DRAFT)
                .orElseGet(() -> submissions.saveAndFlush(new ProofSubmission(campaign.id(), round)));
        if (draft.getRound() != round) {
            throw new DeliveryProofConflictException("The saved draft belongs to an earlier proof round.");
        }

        List<ProofLink> existingLinks = links.findBySubmissionIdOrderById(draft.getId());
        List<ProofFile> existingFiles = files.findBySubmissionIdOrderById(draft.getId());
        ProofDraftRequest change = request == null ? new ProofDraftRequest(null, null) : request;

        if (change.links() != null) {
            List<String> normalized = normalizeDraftLinks(change.links());
            links.deleteAll(existingLinks);
            links.saveAll(normalized.stream().map(url -> new ProofLink(draft.getId(), url)).toList());
        }

        Set<Long> retained = retainedIds(change.retainedFileIds(), existingFiles);
        List<ProofFile> removed = existingFiles.stream().filter(file -> !retained.contains(file.getId())).toList();
        if (retained.size() + uploads.size() > MAX_FILES) {
            throw new InvalidDeliveryProofException("A proof can contain at most 5 screenshots.");
        }
        List<ProofImageValidator.ValidatedImage> validated = uploads.stream()
                .map(ProofImageValidator::validate)
                .toList();

        files.deleteAll(removed);
        storageChanges.deleteAfterCommit.addAll(removed.stream().map(ProofFile::getStorageKey).toList());
        for (ProofImageValidator.ValidatedImage image : validated) {
            String key = "proof/" + campaign.id() + "/" + draft.getId() + "/"
                    + UUID.randomUUID() + "." + image.extension();
            byte[] bytes = image.bytes();
            storage.store(key, bytes, image.contentType());
            storageChanges.deleteAfterRollback.add(key);
            files.save(new ProofFile(draft.getId(), key, image.contentType(), bytes.length));
        }
        return draft;
    }

    private static List<String> normalizeDraftLinks(List<String> requested) {
        // Without a cap, one request within the multipart limit could insert thousands of link rows.
        if (requested.size() > MAX_LINKS) {
            throw new InvalidDeliveryProofException("A proof can contain at most " + MAX_LINKS + " links.");
        }
        List<String> normalized = new ArrayList<>(requested.size());
        for (String value : requested) {
            String link = value == null ? "" : value.trim();
            if (link.length() > MAX_URL_LENGTH) {
                throw new InvalidDeliveryProofException("A proof link cannot exceed 2048 characters.");
            }
            normalized.add(link);
        }
        return List.copyOf(normalized);
    }

    private static Set<Long> retainedIds(List<Long> requested, List<ProofFile> existing) {
        Set<Long> existingIds = new HashSet<>();
        existing.forEach(file -> existingIds.add(file.getId()));
        if (requested == null) {
            return existingIds;
        }
        Set<Long> retained = new HashSet<>();
        for (Long id : requested) {
            if (id == null || !existingIds.contains(id)) {
                throw new InvalidDeliveryProofException("A retained screenshot does not belong to this draft.");
            }
            if (!retained.add(id)) {
                throw new InvalidDeliveryProofException("A retained screenshot was listed more than once.");
            }
        }
        return retained;
    }

    private static void validateFinalLinks(List<ProofLink> proofLinks) {
        if (proofLinks.isEmpty()) {
            throw new InvalidDeliveryProofException("Add at least one link before sending the proof.");
        }
        for (ProofLink proofLink : proofLinks) {
            String value = proofLink.getUrl();
            if (value == null || value.isBlank()) {
                throw new InvalidDeliveryProofException("Every proof link is required before sending.");
            }
            try {
                URI uri = new URI(value);
                String scheme = uri.getScheme();
                if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                        || uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new InvalidDeliveryProofException("Every proof link must be a valid http or https URL.");
                }
            } catch (URISyntaxException e) {
                throw new InvalidDeliveryProofException("Every proof link must be a valid http or https URL.");
            }
        }
    }

    private DeliveryProofResponse response(ProofCampaign campaign, boolean includeDraft) {
        List<DeliveryProofResponse.Submission> visible = submissions.findByCampaignIdOrderByRoundAsc(campaign.id())
                .stream()
                .filter(submission -> includeDraft || submission.getStatus() == ProofSubmissionStatus.SUBMITTED)
                .map(submission -> mapper.toSubmission(submission,
                        links.findBySubmissionIdOrderById(submission.getId()),
                        files.findBySubmissionIdOrderById(submission.getId())))
                .toList();
        return mapper.toResponse(campaign, visible);
    }

    private StorageChanges registerStorageChanges() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Delivery-proof storage changes require a transaction.");
        }
        StorageChanges changes = new StorageChanges();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // An unknown result may have committed. Keep both sets rather than risk deleting evidence.
                List<String> cleanup = switch (status) {
                    case STATUS_COMMITTED -> changes.deleteAfterCommit;
                    case STATUS_ROLLED_BACK -> changes.deleteAfterRollback;
                    default -> List.of();
                };
                cleanup.forEach(DeliveryProofServiceImpl.this::deleteQuietly);
            }
        });
        return changes;
    }

    private void deleteQuietly(String key) {
        try {
            storage.delete(key);
        } catch (RuntimeException e) {
            // The database remains authoritative. A failed draft cleanup leaves a private orphan, never a missing
            // submitted proof; log only the opaque key and exception type so no uploaded data is exposed.
            LOGGER.error("Could not clean up private proof object {} ({}).", key, e.getClass().getSimpleName());
        }
    }

    private static List<ProofUpload> safeUploads(List<ProofUpload> uploads) {
        return uploads == null ? List.of() : List.copyOf(uploads);
    }

    private static final class StorageChanges {
        private final List<String> deleteAfterCommit = new ArrayList<>();
        private final List<String> deleteAfterRollback = new ArrayList<>();
    }
}
