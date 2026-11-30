package com.glr.deenwallet.admin;

/** Totals for the admin dashboard. totalVolumeSle is in whole SLE (the stored minor units divided by 100). */
public record AdminStatsResponse(
        long totalUsers,
        long verifiedUsers,
        long totalTransactions,
        double totalVolumeSle,
        long lockedUsers,
        long activeUsers
) {
}
