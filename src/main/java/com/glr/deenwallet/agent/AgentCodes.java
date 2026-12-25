package com.glr.deenwallet.agent;

import jakarta.persistence.EntityManager;

import java.security.SecureRandom;

/** Makes the random 6-character code every agent has: either six digits, or three letters and three digits mixed together. */
public final class AgentCodes {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ"; // no I or O
    private static final String DIGITS = "23456789";                   // no 0 or 1, so a code is never misread

    private AgentCodes() { }

    /** A fresh code that no other agent has. */
    public static String next(EntityManager em) {
        for (int i = 0; i < 100; i++) {
            String c = candidate();
            Number used = (Number) em.createNativeQuery("SELECT COUNT(*) FROM agent_profiles WHERE agent_code = :c").setParameter("c", c).getSingleResult();
            if (used.longValue() == 0) return c;
        }
        throw new IllegalStateException("Could not make a free agent code.");
    }

    static String candidate() {
        char[] out = new char[6];
        if (RANDOM.nextBoolean()) {
            for (int i = 0; i < 6; i++) out[i] = (char) ('2' + RANDOM.nextInt(8));
            return new String(out);
        }
        for (int i = 0; i < 3; i++) out[i] = LETTERS.charAt(RANDOM.nextInt(LETTERS.length()));
        for (int i = 3; i < 6; i++) out[i] = DIGITS.charAt(RANDOM.nextInt(DIGITS.length()));
        for (int i = 5; i > 0; i--) {
            int j = RANDOM.nextInt(i + 1);
            char t = out[i]; out[i] = out[j]; out[j] = t;
        }
        return new String(out);
    }
}
