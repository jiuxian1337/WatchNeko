package cc.watchneko.checks.impl.scaffolding;

import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

final class ScaffoldPlacementQueue {
    private static final long MAX_CONFIRMATION_AGE = TimeUnit.MILLISECONDS.toNanos(750);
    private final ArrayDeque<ScaffoldPlacement> requests = new ArrayDeque<>();

    void add(ScaffoldPlacement request) {
        discardExpired(request.nanos());
        if (requests.size() == 32) {
            requests.removeFirst();
        }
        requests.addLast(request);
    }

    ScaffoldPlacement confirm(Vector3i support, Vector3i placed, long now) {
        discardExpired(now);
        ScaffoldPlacement confirmed = null;
        boolean ambiguous = false;
        for (Iterator<ScaffoldPlacement> iterator = requests.iterator(); iterator.hasNext(); ) {
            ScaffoldPlacement request = iterator.next();
            if (now - request.nanos() < 0) break;
            if (request.support().equals(support) && request.placed().equals(placed)) {
                iterator.remove();
                ambiguous |= confirmed != null;
                confirmed = request;
            }
        }
        return ambiguous ? null : confirmed;
    }

    private void discardExpired(long now) {
        while (!requests.isEmpty() && now - requests.peekFirst().nanos() > MAX_CONFIRMATION_AGE) {
            requests.removeFirst();
        }
    }

    void clear() {
        requests.clear();
    }
}
