package cc.watchneko.checks.impl.scaffolding;

import com.github.retrooper.packetevents.util.Vector3i;

record ScaffoldPlacement(long id, Vector3i support, Vector3i placed, long nanos,
                         boolean standardBridge, boolean grounded, float turn) {
}
