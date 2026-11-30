package com.glr.deenwallet.settings;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** A single key/value application setting stored in the database, such as the support WhatsApp number. */
@Entity
@Table(name = "app_settings")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AppSetting {

    @Id
    @Column(name = "setting_key", length = 60)
    private String key;

    @Column(name = "setting_value", nullable = false, length = 500)
    private String value;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
