package com.rtm516.mcxboxbroadcast.core.exceptions;

public class SessionCreationException extends Exception {
    public SessionCreationException(String message) {
        super(message);
    }

    public SessionCreationException(String message, Throwable cause) {
        super(message, cause);
    }
}
