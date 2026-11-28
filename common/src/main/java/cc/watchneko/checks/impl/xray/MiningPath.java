package cc.watchneko.checks.impl.xray;

import com.github.retrooper.packetevents.util.Vector3i;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class MiningPath {
    record Metrics(int blocks, int turns, int branches, int yShifts, boolean straight, Set<Vector3i> connected) {}

    @Nullable
    static Metrics measure(Vector3i start, Vector3i ore, Vector3i opener, Set<Vector3i> excavated, int yShiftMin) {
        if (MiningGeometry.distanceSquared(ore, opener) != 1 || !excavated.contains(opener)) return null;
        Set<Vector3i> cells = new HashSet<>(excavated);
        cells.add(start);
        Map<Vector3i, Vector3i> parents = new HashMap<>();
        ArrayDeque<Vector3i> queue = new ArrayDeque<>();
        parents.put(start, null);
        queue.add(start);
        while (!queue.isEmpty()) {
            Vector3i position = queue.remove();
            for (Vector3i neighbor : MiningGeometry.faces(position)) {
                if (!cells.contains(neighbor) || parents.containsKey(neighbor)) continue;
                parents.put(neighbor, position);
                queue.add(neighbor);
            }
        }
        if (!parents.containsKey(opener)) return null;
        List<Vector3i> route = new ArrayList<>();
        for (Vector3i position = opener; position != null; position = parents.get(position)) route.add(position);
        Collections.reverse(route);

        Set<Vector3i> connected = new HashSet<>(parents.keySet());
        connected.remove(start);
        int minY = start.y;
        int maxY = minY;
        int turns = 0;
        int previousX = 0;
        int previousZ = 0;
        int horizontalSteps = 0;
        int yShifts = 0;
        int verticalDirection = 0;
        int verticalTravel = 0;
        for (int index = 1; index < route.size(); index++) {
            Vector3i previous = route.get(index - 1);
            Vector3i current = route.get(index);
            int dx = current.x - previous.x;
            int dz = current.z - previous.z;
            int dy = current.y - previous.y;
            if (dy == 0) {
                if (horizontalSteps++ > 0 && (dx != previousX || dz != previousZ)) turns++;
                previousX = dx;
                previousZ = dz;
                continue;
            }
            minY = Math.min(minY, current.y);
            maxY = Math.max(maxY, current.y);
            int direction = Integer.signum(dy);
            if (direction != verticalDirection) {
                if (verticalTravel >= yShiftMin) yShifts++;
                verticalDirection = direction;
                verticalTravel = 0;
            }
            verticalTravel += Math.abs(dy);
        }
        if (verticalTravel >= yShiftMin) yShifts++;
        double displacement = Math.hypot(opener.x - start.x, opener.z - start.z);
        boolean straight = displacement >= 10 && maxY - minY <= 2 && displacement >= 0.66 * horizontalSteps;

        // Group vertical cells for branch counting so headroom and floor pits stay on the route.
        Map<Vector3i, Column> columns = columns(cells);
        List<Column> routeColumns = new ArrayList<>();
        Column previousColumn = null;
        for (Vector3i position : route) {
            Column column = columns.get(position);
            if (column != previousColumn) {
                routeColumns.add(column);
                previousColumn = column;
            }
        }
        return new Metrics(connected.size(), turns, branches(routeColumns), yShifts, straight, Set.copyOf(connected));
    }

    private static Map<Vector3i, Column> columns(Set<Vector3i> cells) {
        Map<Vector3i, Column> columns = new HashMap<>();
        for (Vector3i cell : cells) {
            if (cells.contains(MiningGeometry.offset(cell, 0, -1, 0))) continue;
            Column column = new Column();
            Vector3i position = cell;
            do {
                columns.put(position, column);
                position = MiningGeometry.offset(position, 0, 1, 0);
            } while (cells.contains(position));
        }
        for (Map.Entry<Vector3i, Column> entry : columns.entrySet()) {
            Vector3i position = entry.getKey();
            Column column = entry.getValue();
            connect(column, columns.get(MiningGeometry.offset(position, 1, 0, 0)));
            connect(column, columns.get(MiningGeometry.offset(position, 0, 0, 1)));
        }
        return columns;
    }

    private static void connect(Column a, @Nullable Column b) {
        if (b == null) return;
        a.neighbors.add(b);
        b.neighbors.add(a);
    }

    private static int branches(List<Column> route) {
        Set<Column> mainRoute = new HashSet<>(route);
        Set<Column> visited = new HashSet<>();
        ArrayDeque<Column> queue = new ArrayDeque<>();
        int branches = 0;
        for (Column attachment : route) {
            for (Column neighbor : attachment.neighbors) {
                if (mainRoute.contains(neighbor) || !visited.add(neighbor)) continue;
                boolean rejoins = false;
                queue.add(neighbor);
                while (!queue.isEmpty()) {
                    for (Column next : queue.remove().neighbors) {
                        if (mainRoute.contains(next)) {
                            rejoins |= next != attachment;
                        } else if (visited.add(next)) {
                            queue.add(next);
                        }
                    }
                }
                if (!rejoins) branches++;
            }
        }
        return branches;
    }

    private static final class Column {
        private final Set<Column> neighbors = new HashSet<>(4);
    }
}
