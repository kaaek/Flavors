package com.flavors.repository;

import com.flavors.entity.AppUser;
import com.flavors.enums.UserStatus;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface AppUserRepository extends JpaRepository<AppUser, Long>, JpaSpecificationExecutor<AppUser> {

    // lower() on both sides matches the unique index on lower(email) in V1, so the lookup uses it
    // and Bob@x.com finds bob@x.com.
    @Query("select u from AppUser u where lower(u.email) = lower(:email)")
    Optional<AppUser> findByEmailIgnoreCase(String email);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select u from AppUser u where u.id = :id")
    Optional<AppUser> findByIdForSession(long id);

    @Modifying(clearAutomatically = true)
    @Query("update AppUser u set u.status = :status, u.updatedAt = :at where u.id = :id and u.status = :previousStatus")
    int changeStatus(long id, UserStatus previousStatus, UserStatus status, Instant at);
}
