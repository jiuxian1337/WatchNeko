package cc.watchneko.cloud;

import com.google.gson.annotations.SerializedName;

/**
 * A verdict as the cloud classified it, by applying its own classification thresholds to the score.
 *
 * <p>{@code uncertain} means the model declined to call the sample; it counts as no evidence.
 */
public enum VerdictLabel {

    @SerializedName("cheat_like")
    CHEAT_LIKE,

    @SerializedName("legit_like")
    LEGIT_LIKE,

    @SerializedName("uncertain")
    UNCERTAIN
}
