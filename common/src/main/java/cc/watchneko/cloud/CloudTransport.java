package cc.watchneko.cloud;

/**
 * The network seam behind {@link CloudClient}.
 */
public interface CloudTransport {

    CloudResponse exchange(CloudRequest request);
}
