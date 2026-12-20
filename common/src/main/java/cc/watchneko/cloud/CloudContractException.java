package cc.watchneko.cloud;

/**
 * The cloud answered with a response the contract does not allow.
 *
 * <p>Thrown instead of returning a half-parsed object, so the caller can fail open without inspecting a
 * malformed response.
 */
public class CloudContractException extends RuntimeException {

    private final int status;
    private final int retryAfterSeconds;
    private final int nextBatchLimit;

    public CloudContractException(int status, String message) {
        this(status, message, -1, 0);
    }

    CloudContractException(int status, String message, int retryAfterSeconds, int nextBatchLimit) {
        super(message);
        this.status = status;
        this.retryAfterSeconds = retryAfterSeconds;
        this.nextBatchLimit = nextBatchLimit;
    }

    /**
     * The HTTP status the cloud answered with.
     *
     * <p>429 means over quota: back off and send less, rather than treating it as an outage.
     */
    public int status() {
        return status;
    }

    public boolean hasQuotaAdvice() {
        return status == 429 && (retryAfterSeconds > 0 || (retryAfterSeconds == 0 && nextBatchLimit > 0));
    }

    int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    int nextBatchLimit() {
        return nextBatchLimit;
    }
}
