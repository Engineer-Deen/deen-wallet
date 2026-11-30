package com.glr.deenwallet.admin;

import java.util.List;

/** Error counts for the admin dashboard, taken from app error reports, with a split by error type. */
public record AdminErrorStatsResponse(
        long totalErrors,
        long errorsLast24h,
        long errorsLast7d,
        // User-app errors come first because that app has far more users than the admin app.
        long userAppErrorsLast24h,
        long adminAppErrorsLast24h,
        List<ErrorTypeCount> byType
) {
    public record ErrorTypeCount(
            String errorType,
            long count
    ) {
    }
}
