package cc.watchneko.cloud;

/**
 * One response as the plugin received it.
 *
 * @param status HTTP status code
 * @param body   raw JSON body, as the transport read it
 * @param retryAfter optional HTTP retry delay
 * @param batchLimit optional sample capacity for the next inference request
 */
public record CloudResponse(int status, String body, String retryAfter, String batchLimit) {
    public CloudResponse(int status, String body) {
        this(status, body, null, null);
    }
}
