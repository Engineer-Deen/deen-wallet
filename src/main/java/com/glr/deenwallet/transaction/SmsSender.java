package com.glr.deenwallet.transaction;

/** Sends a text message to a phone number. */
public interface SmsSender {
    void send(String phoneNumber, String message);
}
