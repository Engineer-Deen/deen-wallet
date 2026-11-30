package com.glr.deenwallet.notification;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Stores and reads in-app notifications. Every read and update is limited to the owning user. */
@Service
@RequiredArgsConstructor
public class NotificationService {

    private final NotificationRepository notificationRepository;

    /** Returns the user's 50 most recent notifications, newest first. */
    @Transactional(readOnly = true)
    public List<NotificationResponse> getForUser(UUID userId) {
        return notificationRepository
                .findTop50ByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(NotificationResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public long getUnreadCount(UUID userId) {
        return notificationRepository.countByUserIdAndReadFalse(userId);
    }

    /** Marks one notification read. Another user's notification is reported as not found. */
    @Transactional
    public void markAsRead(UUID userId, UUID notificationId) {
        Notification notification = notificationRepository
                .findById(notificationId)
                .orElseThrow(() -> new IllegalArgumentException("Notification not found."));

        // Same message as a missing id, so the ids of other users are not revealed.
        if (!notification.getUserId().equals(userId)) {
            throw new IllegalArgumentException("Notification not found.");
        }

        if (!notification.isRead()) {
            notification.setRead(true);
            notificationRepository.save(notification);
        }
    }

    @Transactional
    public void markAllAsRead(UUID userId) {
        notificationRepository.markAllAsRead(userId);
    }

    @Transactional
    public NotificationResponse create(
            UUID userId,
            String type,
            String title,
            String message,
            UUID transactionId,
            String transactionReference
    ) {
        Notification notification = Notification.builder()
                .userId(userId)
                .type(type)
                .title(title)
                .message(message)
                .transactionId(transactionId)
                .transactionReference(transactionReference)
                .read(false)
                .build();

        return NotificationResponse.from(
                notificationRepository.save(notification)
        );
    }
}