package cc.watchneko.cloud;

import java.util.Objects;

/**
 * One sample on the wire: a feature vector plus the identifiers needed to route it and match it back.
 *
 * <p>Raw angles are not part of the contract; the player name is sent in plain text so the cloud can
 * attribute samples to a person and an operator can find and undo an upload by name.
 *
 * @param sampleId   plugin-generated id, so a verdict can be matched back to the sample that caused it
 * @param playerName the player's name, in plain text
 * @param features   the feature vector for the requested protocol version
 */
public record FeatureSample(String sampleId, String playerName, double[] features) {

    public FeatureSample {
        Objects.requireNonNull(sampleId, "sampleId");
        Objects.requireNonNull(playerName, "playerName");
        Objects.requireNonNull(features, "features");
        if (features.length != CloudContract.FEATURE_DIMENSIONS
                && features.length != CloudContract.V2_FEATURE_DIMENSIONS) {
            throw new IllegalArgumentException("Unsupported feature width " + features.length);
        }
    }
}
