package com.flavors.service.impl;

import com.flavors.dto.BranchRegistrationRequest;
import com.flavors.dto.BranchResponse;
import com.flavors.entity.Branch;
import com.flavors.exception.DuplicateBranchException;
import com.flavors.repository.BranchRepository;
import com.flavors.platform.audit.AuditLogger;
import com.flavors.service.BrandBranchService;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BrandBranchServiceImpl implements BrandBranchService {

    private final BranchRepository branches;
    private final AuditLogger auditLogger;

    public BrandBranchServiceImpl(BranchRepository branches, AuditLogger auditLogger) {
        this.branches = branches;
        this.auditLogger = auditLogger;
    }

    @Override
    @Transactional(readOnly = true)
    public List<BranchResponse> list(long brandId) {
        return branches.findByBrandIdOrderByIdAsc(brandId).stream()
                .map(BrandBranchServiceImpl::toResponse)
                .toList();
    }

    @Override
    @Transactional
    public BranchResponse add(long brandId, BranchRegistrationRequest request) {
        String name = request.name().trim();
        String location = request.location().trim();
        // Same brand, same name and location (ignoring case) is the same branch: it would show up twice in
        // the campaign and scanner branch pickers.
        if (branches.existsByBrandIdAndNameIgnoreCaseAndLocationIgnoreCase(brandId, name, location)) {
            throw new DuplicateBranchException();
        }
        Branch branch = branches.save(new Branch(brandId, name, location));
        auditLogger.record("BRANCH_ADDED", "branch", branch.getId());
        return toResponse(branch);
    }

    static String branchKey(String name, String location) {
        return (name.trim() + "\u0000" + location.trim()).toLowerCase(Locale.ROOT);
    }

    private static BranchResponse toResponse(Branch branch) {
        return new BranchResponse(branch.getId(), branch.getName(), branch.getLocation());
    }
}
