package cc.watchneko.cloud;

/**
 * The classification thresholds the model was tuned with.
 *
 * <p>These map a score to a conclusion and are published with the model version that produced the scores.
 * The voting thresholds that turn a run of verdicts into an alert stay in the plugin's config and are not
 * part of this contract.
 *
 * @param cheatLike {@code score >= cheatLike} classifies as {@link VerdictLabel#CHEAT_LIKE}
 * @param legitLike {@code score <= legitLike} classifies as {@link VerdictLabel#LEGIT_LIKE}; between the
 *                  two bounds the verdict is {@link VerdictLabel#UNCERTAIN}
 */
public record Thresholds(double cheatLike, double legitLike) {
}
