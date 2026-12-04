package com.glr.deenwallet.pawapay;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** A customer's permanent "Receive from Abroad" link. Only the newest link of a customer is active. */
@Entity
@Table(name = "abroad_links")
@Getter
@Setter
@NoArgsConstructor
public class AbroadLink {
    @Id
    private UUID id;
    @Column(name = "user_id", nullable = false)
    private UUID userId;
    @Column(nullable = false, unique = true, length = 24)
    private String slug;
    @Column(name = "display_name", nullable = false, length = 120)
    private String displayName;
    @Column(nullable = false)
    private boolean active = true;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "replaced_at")
    private Instant replacedAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = Instant.now();
    }
}
