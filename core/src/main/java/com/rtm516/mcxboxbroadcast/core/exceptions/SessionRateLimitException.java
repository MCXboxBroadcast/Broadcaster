package com.rtm516.mcxboxbroadcast.core.exceptions;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

public final class SessionRateLimitException extends SessionUpdateException {
    private final Duration retryAfter;

    public SessionRateLimitException(String operation, String retryAfter) {
        this(operation, parseRetryAfter(retryAfter, Instant.now()));
    }

    public SessionRateLimitException(String operation, Duration retryAfter) {
        super(operation + " is rate limited");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    static Duration parseRetryAfter(String value, Instant now) {
        if (value == null || value.isBlank()) {
            return Duration.ZERO;
        }

        Duration delay;
        try {
            delay = Duration.ofSeconds(Long.parseLong(value.strip()));
        } catch (NumberFormatException ignored) {
            try {
                delay = Duration.between(now, ZonedDateTime.parse(value.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            } catch (DateTimeParseException invalidDate) {
                return Duration.ZERO;
            }
        }
        return delay.isNegative() ? Duration.ZERO : delay;
    }
}
