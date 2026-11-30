package com.glr.deenwallet.notification;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** Database access for in-app notifications. The app shows the latest 50 per customer. */
public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    List<Notification> findTop50ByUserIdOrderByCreatedAtDesc(UUID userId);

    long countByUserIdAndReadFalse(UUID userId);

    @Modifying
    @Query("""
        UPDATE Notification n
        SET n.read = true
        WHERE n.userId = :userId
          AND n.read = false
    """)
    int markAllAsRead(@Param("userId") UUID userId);
}