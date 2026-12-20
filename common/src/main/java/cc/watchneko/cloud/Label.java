package cc.watchneko.cloud;

import com.google.gson.annotations.SerializedName;

/**
 * The ground truth of a batch of samples, fixed when a recording session starts and sent with the batch.
 */
public enum Label {

    @SerializedName("cheat")
    CHEAT,

    @SerializedName("legit")
    LEGIT
}
