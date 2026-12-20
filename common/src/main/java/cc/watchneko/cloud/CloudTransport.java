package cc.watchneko.cloud;

/**
 * The only thing {@link CloudClient} needs from the network.
 *
 * <p>Keeping HTTP behind this interface lets a caller supply a transport that replays a fixture and
 * observe the request the client built, without starting an HTTP server.
 */
public interface CloudTransport {

    CloudResponse exchange(CloudRequest request);
}
