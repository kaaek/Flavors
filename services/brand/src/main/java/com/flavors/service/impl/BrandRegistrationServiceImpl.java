package com.flavors.service.impl;

import com.flavors.dto.BrandRegistrationRequest;
import com.flavors.dto.BrandRegistrationResponse;
import com.flavors.entity.Brand;
import com.flavors.entity.Branch;
import com.flavors.exception.DuplicateBranchException;
import com.flavors.platform.security.Role;
import com.flavors.repository.BrandRepository;
import com.flavors.repository.BranchRepository;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.service.BrandRegistrationService;
import com.flavors.service.IdentityClient;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BrandRegistrationServiceImpl implements BrandRegistrationService {

    private final BrandRepository brands;
    private final BranchRepository branches;
    private final IdentityClient identity;
    private final AuditLogger auditLogger;
    private final TransactionTemplate tx;
    private final RegistrationActivation activation;

    public BrandRegistrationServiceImpl(BrandRepository brands,
                                        BranchRepository branches, IdentityClient identity,
                                        AuditLogger auditLogger, TransactionTemplate tx,
                                        RegistrationActivation activation) {
        this.brands = brands;
        this.branches = branches;
        this.identity = identity;
        this.auditLogger = auditLogger;
        this.tx = tx;
        this.activation = activation;
    }

    /**
     * Not one transaction any more: the account belongs to the identity service (EEC-95 section 1.3). Identity
     * creates it as PENDING_PROFILE, then this method writes the brand and its branches in one local
     * transaction, then asks identity to activate the account once that has committed. If anything fails, the
     * pending account is deleted again (see {@link RegistrationActivation}).
     */
    @Override
    public BrandRegistrationResponse register(BrandRegistrationRequest request) {
        if (request.branches() == null || request.branches().isEmpty()) {
            throw new IllegalArgumentException("At least one branch is required.");
        }
        Set<String> seen = new HashSet<>();
        for (var branch : request.branches()) {
            if (!seen.add(BrandBranchServiceImpl.branchKey(branch.name(), branch.location()))) {
                throw new DuplicateBranchException();
            }
        }

        // Identity owns accounts, so it alone decides whether the email is taken (DuplicateEmailException, 409);
        // its case-insensitive unique email index also protects concurrent registrations.
        String email = request.email().trim();
        IdentityClient.CreatedUser user = identity.createPending(email, request.password(), Role.BRAND);
        try {
            tx.executeWithoutResult(status -> {
                brands.save(new Brand(user.id(), request.businessName().trim(),
                        request.contactPerson().trim(), request.phone().trim(),
                        request.cuisine(), request.description()));
                branches.saveAll(request.branches().stream()
                        .map(branch -> new Branch(user.id(), branch.name().trim(), branch.location().trim()))
                        .toList());
                auditLogger.record("BRAND_REGISTERED", "app_user", user.id(),
                        Map.of("branchCount", request.branches().size()));
                brands.flush();
            });
        } catch (RuntimeException exception) {
            identity.deletePending(user.id());
            throw exception;
        }
        activation.activate(user.id(), () -> {
            branches.deleteAll(branches.findByBrandId(user.id()));
            brands.deleteById(user.id());
        });

        return new BrandRegistrationResponse(user.id(), user.email(), user.role(),
                request.cuisine() == null || request.cuisine().isBlank() ? null : request.cuisine().trim(),
                request.description() == null || request.description().isBlank() ? null : request.description().trim());
    }
}
