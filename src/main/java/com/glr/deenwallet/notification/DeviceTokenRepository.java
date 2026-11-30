package com.glr.deenwallet.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Push (FCM) device tokens registered by the mobile apps, one row per token. */
public interface DeviceTokenRepository extends JpaRepository<DeviceToken, UUID> {

    List<DeviceToken> findByUserId(UUID userId);

    Optional<DeviceToken> findByFcmToken(String fcmToken);

    // The delete queries carry their own transaction: callers such as the push sender
    // and the logout endpoint are not always inside one, and a modifying query would
    // otherwise throw TransactionRequiredException.
    @Transactional
    @Modifying
    @Query("DELETE FROM DeviceToken d WHERE d.fcmToken = :fcmToken")
    void deleteByFcmToken(@Param("fcmToken") String fcmToken);

    @Transactional
    @Modifying
    @Query("DELETE FROM DeviceToken d WHERE d.userId = :userId AND d.fcmToken = :fcmToken")
    void deleteByUserIdAndFcmToken(@Param("userId") UUID userId, @Param("fcmToken") String fcmToken);
}

