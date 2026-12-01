package com.inventoryerp.lossprevention.application.assistant;

/**
 * A provider that did not answer. {@code transientFailure} when trying again may help (a timeout, a dropped
 * connection, HTTP 408, 429, 500, 502, 503, 504, 529); never for a refusal, a bad key or a bad request.
 */
public class AiProviderException extends Exception {

    private final int status;
    private final boolean transientFailure;

    public AiProviderException(String message, int status, boolean transientFailure) {
        super(message);
        this.status = status;
        this.transientFailure = transientFailure;
    }

    /** The HTTP status, or 0 when there was no answer at all. */
    public int status() {
        return status;
    }

    public boolean transientFailure() {
        return transientFailure;
    }

    /** A provider's HTTP answer outside 2xx. */
    public static AiProviderException http(int status) {
        boolean again = status == 408 || status == 429 || status == 500 || status == 502 || status == 503
                || status == 504 || status == 529;
        return new AiProviderException("provider answered HTTP " + status, status, again);
    }
}
