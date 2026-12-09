package com.phonecam.protocol;

import java.io.IOException;

/** Non-2xx answer from Firebase. {@link #httpCode} is the HTTP status. */
public class FirebaseException extends IOException {
    private static final long serialVersionUID = 1L;
    public final int httpCode;

    public FirebaseException(int httpCode, String message) {
        super(message);
        this.httpCode = httpCode;
    }
}
