package cc.watchneko.cloud;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Writes explicitly recorded event traces under the plugin's data directory. */
public final class ReplayRecording {
    private ReplayRecording() {}

    public static Path save(final Path dataDirectory, final RecordingSession session) throws IOException {
        final Path directory = Files.createDirectories(dataDirectory.resolve("analysis-replays"));
        final String safeName = java.util.UUID.fromString(session.sessionId().substring(3)).toString();
        final Path target = directory.resolve("rs-" + safeName + ".json");
        final Path temporary = Files.createTempFile(directory, "replay-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                CloudJson.writeTo(session.replay(), writer);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
