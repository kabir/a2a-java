package org.a2aproject.sdk.client;

import java.time.Duration;
import java.time.Instant;

import org.a2aproject.sdk.client.transport.spi.SpiCallOptions;
import org.a2aproject.sdk.util.Assert;

/** Local capacity and deadline limits for one live session. These values are never sent on the wire. */
public record LiveSessionOptions(int maxPendingInputs, long maxInputBytes, long maxPendingBytes,
        int maxTrackedReferences, int maxBufferedFrames, long maxBufferedBytes,
        Duration openingTimeout, Duration inputTimeout) {

    public static final int DEFAULT_MAX_PENDING_INPUTS = 16;
    public static final long DEFAULT_MAX_INPUT_BYTES = 1024L * 1024;
    public static final long DEFAULT_MAX_PENDING_BYTES = 4L * 1024 * 1024;
    public static final int DEFAULT_MAX_TRACKED_REFERENCES = 4096;
    public static final int DEFAULT_MAX_BUFFERED_FRAMES = 64;
    public static final long DEFAULT_MAX_BUFFERED_BYTES = 4L * 1024 * 1024;
    public static final Duration DEFAULT_OPENING_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_INPUT_TIMEOUT = Duration.ofSeconds(30);

    private static final LiveSessionOptions DEFAULTS = new LiveSessionOptions(DEFAULT_MAX_PENDING_INPUTS,
            DEFAULT_MAX_INPUT_BYTES, DEFAULT_MAX_PENDING_BYTES, DEFAULT_MAX_TRACKED_REFERENCES,
            DEFAULT_MAX_BUFFERED_FRAMES, DEFAULT_MAX_BUFFERED_BYTES, DEFAULT_OPENING_TIMEOUT,
            DEFAULT_INPUT_TIMEOUT);

    public LiveSessionOptions {
        if (maxPendingInputs < 1 || maxInputBytes < 1 || maxInputBytes == Long.MAX_VALUE
                || maxPendingBytes < 1 || maxTrackedReferences < 1
                || maxBufferedFrames < 1 || maxBufferedBytes < 1) {
            throw new IllegalArgumentException("Live session limits must be positive");
        }
        openingTimeout = positiveTimeout("openingTimeout", Assert.checkNotNullParam("openingTimeout", openingTimeout));
        inputTimeout = positiveTimeout("inputTimeout", Assert.checkNotNullParam("inputTimeout", inputTimeout));
    }

    /** Returns the default live session limits. */
    public static LiveSessionOptions defaults() {
        return DEFAULTS;
    }

    /** Returns a builder initialized with the default live session limits. */
    public static Builder builder() {
        return new Builder(DEFAULTS);
    }

    SpiCallOptions openingCallOptions() {
        return new SpiCallOptions(deadlineAfter(openingTimeout), maxBufferedFrames, maxBufferedBytes);
    }

    SpiCallOptions inputCallOptions(long remainingNanos) {
        return new SpiCallOptions(deadlineAfter(Duration.ofNanos(Math.max(0, remainingNanos))),
                maxBufferedFrames, maxBufferedBytes);
    }

    private static Duration positiveTimeout(String name, Duration value) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        try {
            value.toNanos();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(name + " is too large", overflow);
        }
        return value;
    }

    private static Instant deadlineAfter(Duration duration) {
        try {
            return Instant.now().plus(duration);
        } catch (ArithmeticException overflow) {
            return Instant.MAX;
        }
    }

    /** Builder for selecting finite local limits for a live exchange. */
    public static final class Builder {
        private int maxPendingInputs;
        private long maxInputBytes;
        private long maxPendingBytes;
        private int maxTrackedReferences;
        private int maxBufferedFrames;
        private long maxBufferedBytes;
        private Duration openingTimeout;
        private Duration inputTimeout;

        private Builder(LiveSessionOptions defaults) {
            maxPendingInputs = defaults.maxPendingInputs;
            maxInputBytes = defaults.maxInputBytes;
            maxPendingBytes = defaults.maxPendingBytes;
            maxTrackedReferences = defaults.maxTrackedReferences;
            maxBufferedFrames = defaults.maxBufferedFrames;
            maxBufferedBytes = defaults.maxBufferedBytes;
            openingTimeout = defaults.openingTimeout;
            inputTimeout = defaults.inputTimeout;
        }

        public Builder maxPendingInputs(int value) {
            maxPendingInputs = value;
            return this;
        }

        public Builder maxInputBytes(long value) {
            maxInputBytes = value;
            return this;
        }

        public Builder maxPendingBytes(long value) {
            maxPendingBytes = value;
            return this;
        }

        public Builder maxTrackedReferences(int value) {
            maxTrackedReferences = value;
            return this;
        }

        public Builder maxBufferedFrames(int value) {
            maxBufferedFrames = value;
            return this;
        }

        public Builder maxBufferedBytes(long value) {
            maxBufferedBytes = value;
            return this;
        }

        public Builder openingTimeout(Duration value) {
            openingTimeout = value;
            return this;
        }

        public Builder inputTimeout(Duration value) {
            inputTimeout = value;
            return this;
        }

        public LiveSessionOptions build() {
            return new LiveSessionOptions(maxPendingInputs, maxInputBytes, maxPendingBytes, maxTrackedReferences,
                    maxBufferedFrames, maxBufferedBytes, openingTimeout, inputTimeout);
        }
    }
}
