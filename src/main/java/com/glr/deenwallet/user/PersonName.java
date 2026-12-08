package com.glr.deenwallet.user;

/** A customer's name is kept as "First Last" in one column: the first name is the first word and the last name is everything after it. */
public final class PersonName {

    private PersonName() { }

    /** Cleans the name (single spaces) and checks that it has both a first name and a last name. */
    public static String require(String name) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        int space = n.indexOf(' ');
        if (space < 1 || space == n.length() - 1) throw new IllegalArgumentException("Enter your first name and last name.");
        return n;
    }
}
