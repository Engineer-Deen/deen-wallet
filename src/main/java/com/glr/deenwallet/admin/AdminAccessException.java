package com.glr.deenwallet.admin;

/** Thrown when a signed-in admin is not allowed to use a section or action. The admin stays signed in; only the request is refused. */
public class AdminAccessException extends SecurityException {
    public AdminAccessException(String message) {
        super(message);
    }
}
