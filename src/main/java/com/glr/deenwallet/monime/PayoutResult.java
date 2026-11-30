package com.glr.deenwallet.monime;

/** Monime response for a payout (money sent out to a mobile money or bank account). Status and failure detail come from Monime. */
public record PayoutResult(
        String id,
        String status,
        Money amount,
        String createTime,
        String updateTime,
        FailureDetail failureDetail
) {
    public record FailureDetail(String code, String message) {}
}
