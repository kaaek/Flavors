package com.flavors.repository;

import com.flavors.entity.CreatorProfile;
import java.util.List;
import java.util.Optional;
import org.springframework.data.repository.Repository;

/** Campaign lookups by the creator's user id. */
public interface CreatorProfileRepository extends Repository<CreatorProfile, Long> {

    Optional<CreatorProfile> findById(Long id);

    List<CreatorProfile> findAllById(Iterable<Long> ids);
}
