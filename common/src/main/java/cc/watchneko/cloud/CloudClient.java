package cc.watchneko.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The plugin's side of the wire contract: builds the request, hands it to a {@link CloudTransport}, and
 * reads the answer back into plain records.
 *
 * <p>This class knows the contract's shapes and nothing else. It holds no policy: no retries, no
 * fail-open, no batching, no thresholds, no model state. Those are the caller's (tickets #11–#16), which
 * is what keeps this class stable while the behaviour around it grows.
 */
public final class CloudClient {

    private final CloudTransport transport;
    private final CloudSettings settings;

    public CloudClient(CloudTransport transport, CloudSettings settings) {
        this.transport = transport;
        this.settings = settings;
    }

    /**
     * Fetches the metadata of the model currently in effect.
     *
     * <p>An empty answer means the cloud has no published model yet: the cold start, not a failure. The
     * plugin treats it as "there is nothing to enable" rather than as an error to report, which is why it
     * is modelled as absence rather than as an exception.
     */
    public Optional<ModelMetadata> fetchModelMetadata() {
        CloudResponse response = transport.exchange(
                new CloudRequest("GET", queryPath("model"), headers(false), null));
        if (response.status() == 404) {
            return Optional.empty();
        }
        requireOk(response, "model metadata");
        final ModelMetadata metadata = CloudJson.read(response.body(), ModelMetadata.class);
        requireVersion(metadata.contractVersion());
        if (settings.version() == 2 && (!CloudContract.V2_FEATURE_SCHEMA.equals(metadata.featureSchema())
                || metadata.deploymentGeneration() < 1)) {
            throw new IllegalArgumentException("Unexpected model feature schema");
        }
        return Optional.of(metadata);
    }

    /**
     * Asks the cloud for a verdict on each sample.
     *
     * <p>Samples are sent as one batch; the answer carries one verdict per sample.
     */
    public InferenceResult infer(List<FeatureSample> samples) {
        JsonObject body = sampleBody(settings.version(), samples);

        CloudResponse response = transport.exchange(
                new CloudRequest("POST", queryPath("inference"), headers(true), CloudJson.write(body)));
        requireOk(response, "inference");
        final InferenceResult result = CloudJson.read(response.body(), InferenceResult.class);
        requireVersion(result.contractVersion());
        if (settings.version() == 2 && result.deploymentGeneration() < 1) {
            throw new IllegalArgumentException("Invalid deployment generation");
        }
        return result;
    }

    /**
     * Uploads one recording session's batch of labelled samples.
     *
     * <p>The label covers the whole batch: a session is recorded as either cheat or legit from the start,
     * so there is nothing to sort afterwards.
     */
    public SampleUploadResult uploadSamples(
            String recordingSessionId, Label label, List<FeatureSample> samples) {
        return uploadSamples(recordingSessionId, label, samples, settings.version());
    }

    public SampleUploadResult uploadSamples(
            String recordingSessionId, Label label, List<FeatureSample> samples, int version) {
        JsonObject body = sampleBody(version, samples);
        body.addProperty("recording_session_id", recordingSessionId);
        body.add("label", CloudJson.toTree(label));

        CloudResponse response = transport.exchange(
                new CloudRequest("POST", "/v" + version + "/samples", headers(true), CloudJson.write(body)));
        requireOk(response, "sample upload");
        return CloudJson.read(response.body(), SampleUploadResult.class);
    }

    private String queryPath(final String operation) {
        final String path = "/v" + settings.version() + "/" + operation;
        return settings.shadow() ? path + "?shadow=true" : path;
    }

    private void requireVersion(final int actual) {
        if (actual != settings.version()) {
            throw new IllegalArgumentException("Unexpected cloud protocol version " + actual);
        }
    }

    private static JsonObject sampleBody(final int version, final List<FeatureSample> samples) {
        final int dimensions = CloudContract.featureDimensions(version);
        final JsonObject body = new JsonObject();
        body.addProperty("contract_version", version);
        if (version == 2) {
            body.addProperty("feature_schema", CloudContract.V2_FEATURE_SCHEMA);
        }
        final JsonArray array = new JsonArray();
        for (final FeatureSample sample : samples) {
            if (sample.features().length != dimensions) {
                throw new IllegalArgumentException("Sample does not match protocol version " + version);
            }
            array.add(sampleToJson(sample));
        }
        body.add("samples", array);
        return body;
    }

    private Map<String, String> headers(boolean carriesJsonBody) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(CloudContract.HEADER_AUTHORIZATION,
                CloudContract.AUTHORIZATION_SCHEME + " " + settings.apiKey());
        headers.put(CloudContract.HEADER_SERVER_ID, settings.serverId());
        if (carriesJsonBody) {
            headers.put(CloudContract.HEADER_CONTENT_TYPE, CloudContract.CONTENT_TYPE_JSON);
        }
        return headers;
    }

    private static JsonObject sampleToJson(FeatureSample sample) {
        JsonObject json = new JsonObject();
        json.addProperty("sample_id", sample.sampleId());
        json.addProperty("player_name", sample.playerName());

        JsonArray features = new JsonArray();
        for (double value : sample.features()) {
            features.add(value);
        }
        json.add("features", features);
        return json;
    }

    private static void requireOk(CloudResponse response, String operation) {
        if (response.status() != 200) {
            throw new CloudContractException(
                    response.status(), operation + " answered " + response.status() + ": " + response.body(),
                    headerInteger(response.retryAfter(), -1), headerInteger(response.batchLimit(), 0));
        }
    }

    private static int headerInteger(String value, int fallback) {
        if (value != null) {
            try {
                final int parsed = Integer.parseInt(value.trim());
                return parsed >= 0 ? parsed : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
