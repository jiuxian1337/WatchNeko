package cc.watchneko.utils.data;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;

@AllArgsConstructor
@Getter
@Setter
public class CooldownData {
    int ticksRemaining;
    int transaction;
    long expiresAtNanos;

    public CooldownData(int ticksRemaining, int transaction) {
        this(ticksRemaining, transaction, Long.MAX_VALUE);
    }

    public void tick() {
        ticksRemaining--;
    }
}
