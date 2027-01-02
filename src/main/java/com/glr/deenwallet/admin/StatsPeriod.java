package com.glr.deenwallet.admin;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * The time window of a running total on an admin screen, so a total can start over: DAY (from midnight today), WEEK (from Monday),
 * MONTH (from the 1st) or ALL (since the beginning). The clock is the server's time zone.
 */
public final class StatsPeriod {

    private StatsPeriod() { }

    /** DAY, WEEK, MONTH or ALL; anything else means MONTH. */
    public static String normalize(String period) {
        String p = period == null ? "" : period.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (p) { case "DAY", "WEEK", "MONTH", "ALL" -> p; default -> "MONTH"; };
    }

    /** The moment the window starts. */
    public static Instant start(String period) {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        return switch (normalize(period)) {
            case "DAY" -> today.atStartOfDay(zone).toInstant();
            case "WEEK" -> today.with(DayOfWeek.MONDAY).atStartOfDay(zone).toInstant();
            case "MONTH" -> today.withDayOfMonth(1).atStartOfDay(zone).toInstant();
            default -> Instant.EPOCH;
        };
    }
}
