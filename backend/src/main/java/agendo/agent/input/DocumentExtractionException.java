package agendo.agent.input;

public final class DocumentExtractionException extends RuntimeException {
    public enum Reason { SIZE_LIMIT, UNSUPPORTED_TYPE, MALFORMED, ENCRYPTED, UNSAFE_CONTENT, TIMEOUT }

    private final Reason reason;

    DocumentExtractionException(Reason reason, String message) {
        this(reason, message, null);
    }

    DocumentExtractionException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
