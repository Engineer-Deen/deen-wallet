package com.glr.deenwallet.monitoring;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Decides when a run of "soft" failures (wrong password or PIN, too many requests, rejected logins) is worth showing in the
 * admin attack section. One customer who mistypes a PIN or password twice is not an attack, so those events are kept out of the
 * list until the same address has made 10 of them within 10 minutes - the speed of a bot, not of a person.
 * From then on the address stays flagged for one hour. Clear attacks (SQL injection, scanners, admin probing) never go through here.
 * No Spring and no database, so it can be tested on its own.
 */
final class AttackGate {

    static final long WINDOW_MS = 10 * 60_000L;
    static final long FLAG_MS = 60 * 60_000L;
    static final int LIMIT = 10;
    private static final int MAX_IPS = 20_000;

    static final int QUIET = 0;
    static final int CROSSED = 1;
    static final int FLAGGED = 2;

    private final Map<String, ArrayDeque<Long>> hits = new HashMap<>();
    private final Map<String, Long> flagged = new HashMap<>();

    /** Notes one soft failure. QUIET: not yet; CROSSED: this one reached the limit; FLAGGED: the address is already flagged. */
    synchronized int hit(String ip, long now) {
        Long until = flagged.get(ip);
        if (until != null) {
            if (until > now) return FLAGGED;
            flagged.remove(ip);
        }
        if ((hits.size() >= MAX_IPS || flagged.size() >= MAX_IPS) && !hits.containsKey(ip)) purge(now);
        ArrayDeque<Long> q = hits.computeIfAbsent(ip, k -> new ArrayDeque<>());
        while (!q.isEmpty() && q.peekFirst() < now - WINDOW_MS) q.pollFirst();
        q.addLast(now);
        return q.size() >= LIMIT ? CROSSED : QUIET;
    }

    /** Keeps the address flagged for one hour (used after a CROSSED answer was accepted). */
    synchronized void flag(String ip, long now) {
        hits.remove(ip);
        flagged.put(ip, now + FLAG_MS);
    }

    /** Forgets the recent failures of an address (it turned out to be a real customer). */
    synchronized void forget(String ip) {
        hits.remove(ip);
    }

    private void purge(long now) {
        hits.values().removeIf(q -> q.isEmpty() || q.peekLast() < now - WINDOW_MS);
        flagged.values().removeIf(t -> t <= now);
        if (hits.size() >= MAX_IPS) hits.clear(); // a flood from many addresses: forget, never grow without limit
        if (flagged.size() >= MAX_IPS) flagged.clear();
    }
}
