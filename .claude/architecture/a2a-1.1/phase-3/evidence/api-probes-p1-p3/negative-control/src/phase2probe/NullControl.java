package phase2probe;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public final class NullControl {
    static @Nullable String value() { return null; }

    static int length() {
        return value().length();
    }
}
