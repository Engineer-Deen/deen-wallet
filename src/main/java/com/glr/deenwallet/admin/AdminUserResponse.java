package com.glr.deenwallet.admin;

import com.glr.deenwallet.user.User;

import java.time.Instant;
import java.util.UUID;

/** User details shown to admins in the admin app. Built from a User; contains no PIN or password data. */
public record AdminUserResponse(
        UUID id,
        String fullName,
        String username,
        String phone,
        String email,
        String accountNumber,
        boolean emailVerified,
        boolean phoneVerified,
        boolean active,
        boolean locked,
        int pinAttempts,
        int loginFailedAttempts,
        boolean adminRecoveryRequired,
        Instant loginLockedUntil,
        Instant createdAt,
        String role,
        boolean mainAdmin,
        java.util.List<String> deniedSections) {

    public static AdminUserResponse from(User u) {
        return new AdminUserResponse(
                u.getId(), u.getFullName(), u.getUsername(), u.getPhone(), u.getEmail(),
                u.getAccountNumber(), u.isEmailVerified(), u.isPhoneVerified(), u.isActive(),
                u.isLocked(), u.getPinAttempts(), u.getLoginFailedAttempts(),
                u.isAdminRecoveryRequired(), u.getLoginLockedUntil(), u.getCreatedAt(), u.getRole(),
                u.isMainAdmin(), AdminSections.parse(u.getDeniedSections()));
    }
}
