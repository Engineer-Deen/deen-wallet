package com.glr.deenwallet.pawapay;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface AbroadLinkRepository extends JpaRepository<AbroadLink, UUID> {

    Optional<AbroadLink> findBySlugAndActiveTrue(String slug);

    Optional<AbroadLink> findByUserIdAndActiveTrue(UUID userId);

    boolean existsBySlug(String slug);
}
