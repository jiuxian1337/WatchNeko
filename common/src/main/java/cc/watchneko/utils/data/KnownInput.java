package cc.watchneko.utils.data;

import org.jetbrains.annotations.Contract;

public record KnownInput(boolean forward, boolean backward, boolean left, boolean right,
                         boolean jump, boolean shift, boolean sprint) {
    public static final KnownInput DEFAULT = new KnownInput(false, false, false, false, false, false, false);

    @Contract(pure = true)
    public boolean hasHorizontalInput() {
        return forward != backward || left != right;
    }
}
