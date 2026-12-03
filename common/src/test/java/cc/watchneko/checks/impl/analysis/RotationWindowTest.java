package cc.watchneko.checks.impl.analysis;

import cc.watchneko.analysis.RotationWindow;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RotationWindowTest {
    @Test
    void distinguishesPermanentlyMissingHistoryFromPendingFrames() {
        final RotationWindow window = new RotationWindow();
        for (int seq = 1; seq <= 10; seq++) {
            window.append(seq, seq, 1, -1);
        }
        assertEquals(RotationWindow.State.INCOMPLETE, window.state(2));
        assertEquals(RotationWindow.State.WAITING_FOR_ROTATIONS, window.state(10));
        for (int seq = 11; seq <= 15; seq++) {
            window.append(seq, seq, 1, -1);
        }
        assertEquals(RotationWindow.State.READY, window.state(10));
        window.append(17, 17, 1, -1);
        assertEquals(RotationWindow.State.INCOMPLETE, window.state(12));
    }

    @Test
    void rejectsAnUnknownFeatureVersionInsteadOfSilentlyDowngrading() {
        final RotationWindow window = new RotationWindow();
        for (int seq = 1; seq <= 11; seq++) {
            window.append(seq, seq, 1, -1);
        }
        assertEquals(22, window.extract(6, 1).orElseThrow().features().length);
        assertEquals(34, window.extract(6, 2).orElseThrow().features().length);
        assertThrows(IllegalArgumentException.class, () -> window.extract(6, 3));
    }

    @Test
    void reproducesSharedV1AndV2Features() throws IOException {
        Path fixture = Path.of("contract/fixtures/v2/rotation_sample.json");
        if (!Files.isRegularFile(fixture)) {
            fixture = Path.of("..").resolve(fixture);
        }
        final var sample = JsonParser.parseString(Files.readString(fixture)).getAsJsonObject();
        final RotationWindow window = new RotationWindow();
        sample.getAsJsonArray("rotations").forEach(element -> {
            final var frame = element.getAsJsonObject();
            window.append(frame.get("sequence").getAsLong(), frame.get("elapsed_nanos").getAsLong(),
                    frame.get("delta_yaw").getAsFloat(), frame.get("delta_pitch").getAsFloat());
        });
        final long anchor = sample.get("anchor_sequence").getAsLong();
        for (int version : new int[] {1, 2}) {
            final JsonArray expected = sample.getAsJsonArray("features_v" + version);
            final double[] values = StreamSupport.stream(expected.spliterator(), false)
                    .mapToDouble(value -> value.getAsDouble()).toArray();
            assertArrayEquals(values, window.extract(anchor, version).orElseThrow().features());
        }
    }
}
