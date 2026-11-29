package com.flavors.repository;

import com.flavors.entity.SocialAccount;
import com.flavors.enums.SocialAccountStatus;
import org.springframework.data.repository.Repository;

/** Checks whether a creator has an account in the required state. */
public interface SocialAccountRepository extends Repository<SocialAccount, Long> {

    boolean existsByCreatorIdAndStatus(Long creatorId, SocialAccountStatus status);
}
