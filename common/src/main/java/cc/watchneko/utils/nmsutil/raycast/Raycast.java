package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.player.PlayerData;
import cc.watchneko.predictionengine.MovementBlockShapes;
import cc.watchneko.utils.anticheat.LogUtil;
import cc.watchneko.utils.collisions.CollisionData;
import cc.watchneko.utils.collisions.datatypes.CollisionBox;
import cc.watchneko.utils.collisions.datatypes.ComplexCollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import cc.watchneko.utils.data.HitData;
import cc.watchneko.utils.data.packetentity.PacketEntity;
import cc.watchneko.utils.enums.Pose;
import cc.watchneko.utils.latency.CompensatedWorld;
import cc.watchneko.utils.latency.PlayerPickPositions;
import cc.watchneko.utils.math.Vector3dm;
import cc.watchneko.utils.nmsutil.Materials;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.entity.pose.EntityPose;
import com.github.retrooper.packetevents.protocol.entity.type.EntityType;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.util.Vector3i;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

public final class Raycast {
    public static volatile boolean shadowLog;
    static final int QUERY_BUDGET = 2048;

    private Raycast() {}

    private static WrappedBlockState selectionState(PlayerData player, WrappedBlockState serverState) {
        int stateId = player.getVerifiedClientBlockStateId(serverState.getGlobalId());
        return stateId < 0 ? null : WrappedBlockState.getByGlobalId(player.getClientVersion(), stateId, false);
    }

    private static final class Allocations {
        private static final java.lang.management.ThreadMXBean BEAN = java.lang.management.ManagementFactory.getThreadMXBean();

        static long current() {
            return BEAN instanceof com.sun.management.ThreadMXBean bean && bean.isThreadAllocatedMemorySupported()
                    && bean.isThreadAllocatedMemoryEnabled() ? bean.getCurrentThreadAllocatedBytes() : -1;
        }
    }

    public record BlockHitResult(RaycastHit.Block block, RaycastDecision decision, BlockEvidence evidence) {
        public boolean known() {
            return decision.definiteMatch() && block != null;
        }

        public BlockHitResult resolve(RaycastContext.Turn turn) {
            var result = evidence.resolve(turn);
            return result == decision ? this : from(evidence, result);
        }

        private static BlockHitResult from(BlockEvidence evidence, RaycastDecision decision) {
            if (decision.definiteMatch()) {
                for (var sample : decision.samples()) {
                    if (sample.outcome() == RaycastDecision.Result.MATCH && sample.hit() instanceof RaycastHit.Block hit)
                        return new BlockHitResult(hit, decision, evidence);
                }
            }
            return new BlockHitResult(null, decision, evidence);
        }

        public HitData hit() {
            if (block == null) return null;
            var point = block.point();
            return new HitData(block.position(), new Vector3dm(point.x, point.y, point.z), block.face(),
                    WrappedBlockState.getByGlobalId(CompensatedWorld.blockVersion, block.stateId()));
        }
    }

    public enum PickProfile {
        PLACE(false, false, false), BLOCK_USE(true, false, false), SCAFFOLD_PLACE(true, false, false),
        BREAK(false, false, false), CROSSHAIR(false, false, false),
        POUR_BUCKET(false, false, true), FILL_BUCKET(false, true, true), LILY_PAD(false, true, true);

        private final boolean legacyInteractionShape;
        private final boolean fluidSources;
        private final boolean itemUse;

        PickProfile(boolean legacyInteractionShape, boolean fluidSources, boolean itemUse) {
            this.legacyInteractionShape = legacyInteractionShape;
            this.fluidSources = fluidSources;
            this.itemUse = itemUse;
        }

        boolean checksFace(StateType owner) {
            return this != SCAFFOLD_PLACE && !BlockTags.FENCES.contains(owner) && !BlockTags.WALLS.contains(owner)
                    && !BlockTags.DOORS.contains(owner) && !BlockTags.STAIRS.contains(owner)
                    && !PlaceFaces.EXCEPTIONS.contains(owner);
        }
    }

    private static final class PlaceFaces {
        private static final Set<StateType> EXCEPTIONS = Set.of(StateTypes.LECTERN, StateTypes.CHEST,
                StateTypes.TRAPPED_CHEST, StateTypes.CHORUS_PLANT, StateTypes.KELP, StateTypes.KELP_PLANT,
                StateTypes.TWISTING_VINES, StateTypes.TWISTING_VINES_PLANT, StateTypes.WEEPING_VINES,
                StateTypes.WEEPING_VINES_PLANT, StateTypes.REDSTONE_WIRE);
    }

    private static final class NativeEntityPick {
        // These types inherit Entity.isPickable(), which returns false.
        private static final Set<EntityType> NEVER_PICKABLE = Set.of(EntityTypes.ITEM, EntityTypes.EXPERIENCE_ORB,
                EntityTypes.BLOCK_DISPLAY, EntityTypes.ITEM_DISPLAY, EntityTypes.TEXT_DISPLAY,
                EntityTypes.LIGHTNING_BOLT, EntityTypes.MARKER, EntityTypes.AREA_EFFECT_CLOUD,
                EntityTypes.EVOKER_FANGS, EntityTypes.EYE_OF_ENDER, EntityTypes.OMINOUS_ITEM_SPAWNER);

        private static final Set<EntityType> TAG_CONTROLLED = Set.of(EntityTypes.ARROW, EntityTypes.SPECTRAL_ARROW,
                EntityTypes.TRIDENT, EntityTypes.BREEZE_WIND_CHARGE, EntityTypes.DRAGON_FIREBALL, EntityTypes.EGG,
                EntityTypes.ENDER_PEARL, EntityTypes.EXPERIENCE_BOTTLE, EntityTypes.FIREBALL, EntityTypes.FIREWORK_ROCKET,
                EntityTypes.FISHING_BOBBER, EntityTypes.LLAMA_SPIT, EntityTypes.POTION, EntityTypes.SPLASH_POTION,
                EntityTypes.LINGERING_POTION, EntityTypes.SMALL_FIREBALL, EntityTypes.SNOWBALL, EntityTypes.WIND_CHARGE,
                EntityTypes.WITHER_SKULL);

        private static boolean cannotPick(PlayerData player, EntityType type) {
            return NEVER_PICKABLE.contains(type)
                    || TAG_CONTROLLED.contains(type) && player.tagManager.excludesFromProjectilePick(type);
        }

        private static boolean geometryUnverified(Set<RaycastCompleteness> reasons) {
            return reasons.contains(RaycastCompleteness.ENTITY_SHAPE_UNVERIFIED)
                    || reasons.contains(RaycastCompleteness.ENTITY_INTERPOLATION_UNVERIFIED)
                    || reasons.contains(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
        }
    }

    private static final double TIE_DISTANCE = 1e-7;
    private static final int WATER_CACHE = 1;
    private static final int LAVA_CACHE = 2;
    private static final RaycastHit.Miss MISS = new RaycastHit.Miss();

    private record BlockTarget(RaycastHit.Block hit, int faces, int ownerRank) {}
    record BlockObservation(RaycastHit selected, BlockTarget target, int selectedFaces, int ownerRank,
                            double legacyMissLimitSquared) {}

    enum OwnerOrder {
        LEGACY, VANILLA_DDA, PROVISIONAL
    }

    record FluidShape(CollisionBox low, CollisionBox high, int cacheBit) {
        CollisionBox at(int cacheMask) {
            return (cacheMask & cacheBit) == 0 ? low : high;
        }

        CollisionBox bounds() {
            return high == null ? low : high;
        }
    }

    static final class BlockSnapshot {
        private record Owner(int state, StateType type, CollisionBox shape, FluidShape fluid, CollisionBox faceOverride,
                             boolean overhang, CollisionBox localInsideShape, boolean verifiedShape) {}
        private static final Owner AIR = new Owner(0, null, null, null, null, false, null, true);
        private final Object2ObjectOpenHashMap<Vector3i, Owner> owners = new Object2ObjectOpenHashMap<>(12);
        private final List<Vector3i> extending = new ArrayList<>();
        private RaycastCompleteness failure;
        private boolean uncertainSelectionItem;
        private int ownerVisits;
        private int fluidCaches;
        private final long started = shadowLog ? System.nanoTime() : 0;
        private final long allocated = shadowLog ? Allocations.current() : -1;
        private PlayerData player;
        private PickProfile profile;
        private StateType selectionItem;

        private static BlockSnapshot capture(PlayerData player, RaycastContext context, Vector3i target,
                                             PickProfile pickProfile) {
            BlockSnapshot snapshot = new BlockSnapshot();
            if (context.profile().client() != player.getClientVersion()) {
                snapshot.failure = RaycastCompleteness.CLIENT_VERSION_CHANGED;
                return snapshot;
            }
            // The selection context uses the main-hand item even for offhand use.
            StateType selectionItem = context.profile().usesModernSelection()
                    ? player.inventory.getHeldItem().getType().getPlacedType() : context.heldItem();
            snapshot.player = player;
            snapshot.profile = pickProfile;
            snapshot.selectionItem = selectionItem;
            Function<CompensatedWorld.RayRead, BlockSnapshot> capture = read -> {
                if (target != null) {
                    var block = player.compensatedWorld.getBlock(target);
                    if (read.getFailure() != null) {
                        snapshot.failure = read.getFailure();
                        return snapshot;
                    }
                    snapshot.captureOwner(player, context, pickProfile, selectionItem, target, block);
                }
                for (RaySegment candidate : context.candidates()) {
                    boolean complete = visitOwners(context, candidate, (x, y, z, rank) -> {
                        if (++snapshot.ownerVisits > QUERY_BUDGET) return false;
                        Vector3i position = new Vector3i(x, y, z);
                        if (snapshot.owners.containsKey(position)) return true;
                        WrappedBlockState block = player.compensatedWorld.getBlock(position);
                        if (read.getFailure() != null) return false;
                        snapshot.captureOwner(player, context, pickProfile, selectionItem, position, block);
                        return read.getFailure() == null;
                    });
                    if (!complete || snapshot.ownerVisits > QUERY_BUDGET || read.getFailure() != null) {
                        snapshot.failure = read.getFailure() != null ? read.getFailure()
                                : RaycastCompleteness.QUERY_BUDGET_EXHAUSTED;
                        break;
                    }
                }
                if (read.getFailure() != null) snapshot.failure = read.getFailure();
                return snapshot;
            };
            // Item.use and queued actions must see earlier interactions and client predictions.
            return pickProfile.itemUse ? player.compensatedWorld.withCurrentBlockRead(capture)
                    : player.compensatedWorld.withRayRead(capture);
        }

        // The following look is only observed at the movement boundary; its rays were not part of the captured look set.
        void extend(RaycastContext next, int from) {
            if (player == null) return;
            Function<CompensatedWorld.RayRead, Boolean> capture = read -> {
                for (int i = from; i < next.candidates().size(); i++) {
                    boolean complete = visitOwners(next, next.candidates().get(i), (x, y, z, rank) -> {
                        if (++ownerVisits > QUERY_BUDGET) return false;
                        var position = new Vector3i(x, y, z);
                        if (owners.containsKey(position)) return true;
                        WrappedBlockState block = player.compensatedWorld.getBlock(position);
                        if (read.getFailure() != null) return false;
                        captureOwner(player, next, profile, selectionItem, position, block);
                        return true;
                    });
                    if (!complete || ownerVisits > QUERY_BUDGET || read.getFailure() != null) return false;
                }
                return true;
            };
            if (profile.itemUse) player.compensatedWorld.withCurrentBlockRead(capture);
            else player.compensatedWorld.withRayRead(capture);
        }

        private static boolean visitOwners(RaycastContext context, RaySegment candidate, BlockTraversal.RankedCellVisitor visit) {
            double allowance = context.positionAllowance();
            boolean legacy = context.profile().usesLegacyCrosshair();
            boolean modern = context.profile().usesModernSelection();
            var ray = modern ? candidate : context.atRange(candidate, context.blockRange());
            if (modern) {
                if (allowance == 0) return BlockTraversal.visitRanked(ray.start(), ray.end(), visit);
                // Vanilla tests an outline only when DDA enters its owner. Include its extrapolated endpoints.
                double padding = allowance + (ray.length() + 1) * 1e-7;
                return BlockTraversal.visitPaddedCells(ray, padding, QUERY_BUDGET, visit);
            }
            if ((allowance > 0 || !legacy)
                    && !BlockTraversal.visitPotentialOwners(ray, allowance, QUERY_BUDGET, visit)) return false;
            if (legacy) {
                var stopped = new boolean[1];
                return BlockTraversal.visitLegacy(ray, (x, y, z, rank, entry) -> {
                    stopped[0] = !visit.visit(x, y, z, rank);
                    return !stopped[0];
                }) && !stopped[0];
            }
            return true;
        }

        private RaycastCompleteness coverage(RaycastContext context, RaySegment candidate, int[] visits) {
            if (failure != null) return failure;
            var missing = new boolean[1];
            if (visitOwners(context, candidate, (x, y, z, rank) -> {
                if (++visits[0] > QUERY_BUDGET) return false;
                missing[0] = !owners.containsKey(new Vector3i(x, y, z));
                return !missing[0];
            })) return null;
            return missing[0] ? RaycastCompleteness.WORLD_SNAPSHOT_INCOMPLETE : RaycastCompleteness.QUERY_BUDGET_EXHAUSTED;
        }

        private void captureOwner(PlayerData player, RaycastContext context, PickProfile profile, StateType selectionItem,
                                  Vector3i pos, WrappedBlockState block) {
            var selection = selectionState(player, block);
            if (selection == null) {
                store(pos, block.getGlobalId(), null, null, null, null, null, false);
                return;
            }
            var type = selection.getType();
            if (block.getGlobalId() == 0 && type.isAir()) {
                owners.put(pos, AIR);
                return;
            }
            if (context.profile().usesModernSelection() && type == StateTypes.SCAFFOLDING
                    && (!player.inventory.isPacketInventoryActive
                    || !profile.itemUse && player.packetStateData.selectedSlotChangedThisTick))
                uncertainSelectionItem = true;
            store(pos, block.getGlobalId(), type,
                    selectionShape(player, context, profile, selectionItem, selection, pos.x, pos.y, pos.z),
                    fluidShape(player, profile, selection, pos.x, pos.y, pos.z),
                    context.profile().usesModernSelection() && !type.isAir()
                            && !(type == StateTypes.SCAFFOLDING && selectionItem == StateTypes.SCAFFOLDING)
                            ? BlockSelectionShapes.faceOverride(selection, pos.x, pos.y, pos.z) : null,
                    context.profile().usesModernSelection() && type == StateTypes.LECTERN
                            ? BlockSelectionShapes.lecternLocal(selection) : null,
                    !context.profile().usesModernSelection() || BlockSelectionShapes.verifiedOwner(type));
        }

        private boolean fullCube(Vector3i position) {
            var owner = owners.get(position);
            if (owner == null || owner.overhang() || !(owner.shape() instanceof SimpleCollisionBox box)) return false;
            return box.minX == position.x && box.maxX == position.x + 1
                    && box.minY == position.y && box.maxY == position.y + 1
                    && box.minZ == position.z && box.maxZ == position.z + 1;
        }

        void store(Vector3i position, int state, CollisionBox shape, FluidShape fluid, CollisionBox faceOverride) {
            store(position, state, null, shape, fluid, faceOverride, null, true);
        }

        private void store(Vector3i position, int state, StateType type, CollisionBox shape, FluidShape fluid,
                           CollisionBox faceOverride, CollisionBox localInsideShape, boolean verifiedShape) {
            CollisionBox frozen = freeze(shape);
            boolean overhang = overhang(frozen, position);
            if (overhang) extending.add(position);
            if (fluid != null) fluidCaches |= fluid.cacheBit();
            var frozenFluid = fluid == null ? null : new FluidShape(freeze(fluid.low()), freeze(fluid.high()), fluid.cacheBit());
            owners.put(position, new Owner(state, type, frozen, frozenFluid, freeze(faceOverride), overhang,
                    freeze(localInsideShape), verifiedShape));
        }

        private static CollisionBox freeze(CollisionBox shape) {
            if (shape == null || shape.isNull()) return null;
            if (shape instanceof SimpleCollisionBox box) return box.copy();
            List<SimpleCollisionBox> parts = new ArrayList<>();
            shape.downCast(parts);
            ComplexCollisionBox frozen = new ComplexCollisionBox(parts.size());
            for (SimpleCollisionBox part : parts) frozen.add(part.copy());
            return frozen;
        }

        private static boolean overhang(CollisionBox shape, Vector3i position) {
            if (shape == null) return false;
            if (shape instanceof SimpleCollisionBox box) return overhang(box, position);
            var parts = new ArrayList<SimpleCollisionBox>(4);
            shape.downCast(parts);
            for (var box : parts) if (overhang(box, position)) return true;
            return false;
        }

        private static boolean overhang(SimpleCollisionBox box, Vector3i pos) {
            return box.minX < pos.x || box.minY < pos.y || box.minZ < pos.z
                    || box.maxX > pos.x + 1 || box.maxY > pos.y + 1 || box.maxZ > pos.z + 1;
        }

        private double distanceTo(Vector3i position, Vector3d point, double allowance) {
            Owner owner = owners.get(position);
            if (owner == null) return Double.POSITIVE_INFINITY;
            List<SimpleCollisionBox> boxes = new ArrayList<>(4);
            if (owner.shape() != null) owner.shape().downCast(boxes);
            if (owner.fluid() != null) owner.fluid().bounds().downCast(boxes);
            double distance = Double.POSITIVE_INFINITY;
            for (SimpleCollisionBox box : boxes) distance = Math.min(distance, Raycast.distanceTo(box, point, allowance));
            return distance;
        }

        private boolean hasShape(Vector3i position) {
            Owner owner = owners.get(position);
            return owner != null && (owner.shape() != null || owner.fluid() != null);
        }

        private boolean stableBlockHit(RaySegment ray, RaycastHit.Block hit, double padding, double range,
                                       List<EntityCandidate> entities) {
            var selected = owners.get(hit.position());
            if (hit.inside() || selected.faceOverride() != null || selected.overhang()) return false;
            // Only use a single selectable box per fluid cache choice for this proof.
            double end = Double.NEGATIVE_INFINITY;
            if (selected.fluid() == null && selected.shape() instanceof SimpleCollisionBox box) {
                end = ray.sameFaceEntryEnd(box, hit.face(), padding);
            } else if (selected.shape() == null && selected.fluid() != null
                    && selected.fluid().low() instanceof SimpleCollisionBox low) {
                end = ray.sameFaceEntryEnd(low, hit.face(), padding);
                if (selected.fluid().high() instanceof SimpleCollisionBox high)
                    end = Math.max(end, ray.sameFaceEntryEnd(high, hit.face(), padding));
            }
            if (!Double.isFinite(end) || end * ray.length() >= range) return false;
            return clearPrefix(new RaySegment(ray.start(), ray.pointAt(end)), padding, entities, hit.position(), -1);
        }

        private boolean clearPrefix(RaySegment prefix, double padding, List<EntityCandidate> entities,
                                    Vector3i blockTarget, int entityTarget) {
            for (var entity : entities)
                if (entity.id != entityTarget && intersectsEnvelope(prefix, entity.envelope, padding)) return false;
            for (var entries = owners.object2ObjectEntrySet().fastIterator(); entries.hasNext(); ) {
                var entry = entries.next();
                var other = entry.getValue();
                if (other == AIR || entry.getKey().equals(blockTarget)) continue;
                var pos = entry.getKey();
                if (!other.verifiedShape() && prefix.crossesBounds(pos.x - .5 - padding, pos.y - .5 - padding,
                        pos.z - .5 - padding, pos.x + 1.5 + padding, pos.y + 1.5 + padding,
                        pos.z + 1.5 + padding)) return false;
                if (intersectsEnvelope(prefix, other.shape(), padding)
                        || other.fluid() != null && intersectsEnvelope(prefix, other.fluid().bounds(), padding)) return false;
            }
            return true;
        }

        BlockObservation trace(RaySegment ray, RaySegment.Scratch scratch, Vector3i target, boolean modernInside, OwnerOrder order,
                               int[] cells) {
            var trace = new Trace(scratch, target, modernInside, order);
            var result = trace.cast(ray, 0);
            cells[0] += trace.cells;
            return result;
        }

        private final class Trace implements BlockTraversal.LegacyCellVisitor, BlockTraversal.RankedCellVisitor {
            private final RaySegment.Scratch scratch;
            private final Vector3i target;
            private final boolean modernInside;
            private final boolean legacy, provisional;
            private final Set<Vector3i> direct;
            private final List<RaycastHit> competing;
            private RaySegment ray;
            private BlockTarget best, declared;
            private boolean visitedTarget;
            private boolean unverifiedOwner;
            private int cacheMask, cells;
            private double missLimit;

            private Trace(RaySegment.Scratch scratch, Vector3i target, boolean modernInside, OwnerOrder order) {
                this.scratch = scratch;
                this.target = target;
                this.modernInside = modernInside;
                this.legacy = order == OwnerOrder.LEGACY;
                this.provisional = order == OwnerOrder.PROVISIONAL;
                this.direct = provisional ? new HashSet<>() : Set.of();
                this.competing = provisional ? new ArrayList<>(2) : List.of();
            }

            private BlockObservation cast(RaySegment ray, int cacheMask) {
                if (failure != null) return failedTrace(failure);
                this.ray = ray;
                this.cacheMask = cacheMask;
                best = declared = null;
                visitedTarget = false;
                unverifiedOwner = false;
                missLimit = Double.POSITIVE_INFINITY;
                if (provisional) {
                    direct.clear();
                    competing.clear();
                }
                if (legacy) {
                    if (!BlockTraversal.visitLegacy(ray, this)) return failedTrace(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
                } else {
                    BlockTraversal.visitRanked(ray.start(), ray.end(), this);
                    if (provisional) {
                        for (var pos : extending) {
                            if (direct.contains(pos)) continue;
                            var hit = hitOwner(ray, ray.start(), scratch, pos, owners.get(pos), -1, modernInside, false, cacheMask);
                            if (hit != null && (best == null || hit.hit().distance() <= best.hit().distance() + TIE_DISTANCE))
                                competing.add(hit.hit());
                        }
                    }
                }
                if (unverifiedOwner)
                    return new BlockObservation(ambiguous(List.of(), RaycastCompleteness.UNKNOWN_SHAPE_BOUNDS),
                            null, 0, -1, missLimit);
                if (target != null && !visitedTarget)
                    declared = owners.get(target) == null || owners.get(target).verifiedShape()
                            ? hitOwner(ray, ray.start(), scratch, target, owners.get(target), -1, modernInside, legacy, cacheMask)
                            : null;
                RaycastHit primary = best == null ? MISS : best.hit();
                if (!competing.isEmpty()) {
                    competing.add(0, primary);
                    primary = ambiguous(competing, RaycastCompleteness.AMBIGUOUS_SELECTION);
                }
                return new BlockObservation(primary, declared, best == null ? 0 : best.faces(),
                        best == null ? -1 : best.ownerRank(), missLimit);
            }

            @Override
            public boolean visit(int x, int y, int z, int rank) {
                return visit(x, y, z, rank, ray.start());
            }

            @Override
            public boolean visit(int x, int y, int z, int rank, Vector3d entry) {
                cells++;
                var pos = new Vector3i(x, y, z);
                var owner = owners.get(pos);
                if (owner != null && owner != AIR && !owner.verifiedShape()) {
                    unverifiedOwner = true;
                    return false;
                }
                if (provisional && owner != null && owner.overhang()) direct.add(pos);
                var clip = rank == 0 || !legacy ? ray : new RaySegment(entry, ray.end());
                var hit = hitOwner(clip, ray.start(), scratch, pos, owner, rank, modernInside, legacy, cacheMask);
                if (pos.equals(target)) {
                    visitedTarget = true;
                    declared = hit;
                }
                if (hit != null) {
                    if (best == null) best = hit;
                    else if (hit.hit().distance() <= best.hit().distance() + TIE_DISTANCE)
                        competing.add(hit.hit());
                    if (!provisional) return false;
                } else if (legacy && rank != 0 && (owner == null || owner.shape() == null)) {
                    missLimit = entry.distanceSquared(ray.start());
                }
                return true;
            }
        }

        private static BlockObservation failedTrace(RaycastCompleteness reason) {
            return new BlockObservation(ambiguous(List.of(), reason), null, 0, -1, Double.POSITIVE_INFINITY);
        }

        private BlockTarget hitOwner(RaySegment ray, Vector3d origin, RaySegment.Scratch scratch, Vector3i pos, Owner owner,
                                     int rank, boolean modernInside, boolean legacy, int cacheMask) {
            if (owner == null || owner == AIR) return null;
            var block = shapeHit(ray, scratch, owner.shape(), modernInside, pos, owner.localInsideShape(), legacy);
            var fluid = owner.fluid() == null ? null : shapeHit(ray, scratch, owner.fluid().at(cacheMask),
                    modernInside, legacy ? pos : null);
            var selected = block == null || closer(ray, fluid, block) ? fluid : block;
            if (selected == null) return null;
            var hit = selected.hit();
            // An interaction override supplies a face only; the outline still owns the hit point.
            var override = selected == block ? shapeHit(ray, scratch, owner.faceOverride(), modernInside, null) : null;
            var faceHit = closer(ray, override, selected) ? override.hit() : hit;
            return new BlockTarget(new RaycastHit.Block(pos, faceHit.face(), hit.point(), hit.point().distance(origin),
                    owner.state(), selected.inside() && (modernInside || ray.start().equals(origin))), faceHit.faces(), rank);
        }
    }

    private record ShapeHit(RaySegment.Hit hit, boolean inside) {}

    private static boolean closer(RaySegment ray, ShapeHit first, ShapeHit second) {
        return first != null && first.hit().point().distanceSquared(ray.start()) < second.hit().point().distanceSquared(ray.start());
    }

    private static ShapeHit shapeHit(RaySegment ray, RaySegment.Scratch scratch, CollisionBox shape, boolean modernInside,
                                     Vector3i localOwner) {
        return shapeHit(ray, scratch, shape, modernInside, localOwner, null, localOwner != null);
    }

    private static ShapeHit shapeHit(RaySegment ray, RaySegment.Scratch scratch, CollisionBox shape, boolean modernInside,
                                     Vector3i owner, CollisionBox localInsideShape, boolean legacy) {
        if (shape == null || modernInside && ray.start().distanceSquared(ray.end()) < 1e-7) return null;
        var probe = modernInside ? ray.pointAt(.001) : null;
        // Native tests the inside probe in local coordinates, before translating boxes for clipping.
        if (probe != null && (localInsideShape == null ? scratch.contains(probe, shape)
                : scratch.contains(probe.add(-owner.x, -owner.y, -owner.z), localInsideShape))) {
            var direction = ray.end().subtract(ray.start());
            double x = Math.abs(direction.x), y = Math.abs(direction.y), z = Math.abs(direction.z);
            double max = Math.max(x, Math.max(y, z));
            int faces = 0;
            if (max - x <= TIE_DISTANCE) faces |= 1 << (direction.x > 0 ? BlockFace.WEST : BlockFace.EAST).ordinal();
            if (max - y <= TIE_DISTANCE) faces |= 1 << (direction.y > 0 ? BlockFace.DOWN : BlockFace.UP).ordinal();
            if (max - z <= TIE_DISTANCE) faces |= 1 << (direction.z > 0 ? BlockFace.NORTH : BlockFace.SOUTH).ordinal();
            BlockFace face = insideFace(direction);
            return new ShapeHit(new RaySegment.Hit(.001, probe, face, faces | 1 << face.ordinal()), true);
        }
        var hit = legacy ? scratch.intersectLegacyBlock(ray, shape, owner) : scratch.intersect(ray, shape);
        return hit == null ? null : new ShapeHit(hit, !modernInside && scratch.contains(ray.start(), shape));
    }

    static BlockFace insideFace(Vector3d direction) {
        float x = (float) direction.x, y = (float) direction.y, z = (float) direction.z;
        float ax = Math.abs(x), ay = Math.abs(y), az = Math.abs(z);
        if (ay >= ax && ay >= az) return y > 0 ? BlockFace.DOWN : BlockFace.UP;
        if (az >= ax) return z > 0 ? BlockFace.NORTH : BlockFace.SOUTH;
        return x > 0 ? BlockFace.WEST : BlockFace.EAST;
    }

    private static RaycastHit.Ambiguous ambiguous(List<RaycastHit> hits, RaycastCompleteness reason) {
        return new RaycastHit.Ambiguous(hits, Set.of(reason));
    }

    public record EntityFrame(RaycastContext.Frame actionFrame, ClientVersion client, Vector3d origin,
                              double[] eyeHeights, double range, double movementThreshold,
                              boolean positionReported, boolean canSkipTicks,
                              List<RaycastContext.Look> looks, List<SimpleCollisionBox> boxes, SimpleCollisionBox envelope) {
        public static EntityFrame capture(PlayerData player, PacketEntity target) {
            RaycastContext.Frame actionFrame = RaycastContext.Frame.of(player);
            List<SimpleCollisionBox> boxes = target == null ? List.of() : new ArrayList<>(4);
            boolean complete = target != null && target.collectMovementBoxes(boxes);
            if (!complete) boxes.clear();
            ClientVersion client = player.getClientVersion();
            var current = new RaycastContext.Look(player.xRot, player.yRot);
            var previous = new RaycastContext.Look(player.lastXRot, player.lastYRot);
            var looks = RaycastContext.historicalLooks(client, current, previous);
            return new EntityFrame(actionFrame, client,
                    new Vector3d(player.x, player.y, player.z),
                    player.getPossibleEyeHeights(), entityInteractionRange(player),
                    actionFrame.movementThreshold(), actionFrame.positionReported(), actionFrame.canSkipTicks(),
                    looks, boxes, complete ? target.getPossibleCollisionBoxes() : null);
        }

        public EntityFrame {
            origin = new Vector3d(origin.x, origin.y, origin.z);
            eyeHeights = eyeHeights.clone();
            looks = List.copyOf(looks);
            boxes = boxes.stream().map(SimpleCollisionBox::copy).toList();
            if (envelope != null) envelope = envelope.copy();
        }

        public long order() { return actionFrame.order(); }

        @Override
        public Vector3d origin() { return new Vector3d(origin.x, origin.y, origin.z); }

        @Override
        public double[] eyeHeights() { return eyeHeights.clone(); }

        @Override
        public List<SimpleCollisionBox> boxes() { return boxes.stream().map(SimpleCollisionBox::copy).toList(); }

        @Override
        public SimpleCollisionBox envelope() { return envelope == null ? null : envelope.copy(); }
    }

    public static EntityEvidence captureEntity(PlayerData player, EntityFrame input, int id,
                                                 RaycastContext.Action action, InteractionHand hand,
                                                 Vector3d declaredPoint) {
        return new EntityEvidence(captureEntityQuery(player, input, id, action, hand), declaredPoint);
    }

    public static Query captureEntityQuery(PlayerData player, EntityFrame input, int id,
                                           RaycastContext.Action action, InteractionHand hand) {
        var profile = RaycastContext.Profile.of(player, action);
        var entities = player.compensatedEntities;
        boolean collectGeometry = shadowLog || profile.incomplete().isEmpty();
        var incomplete = EnumSet.noneOf(RaycastCompleteness.class);
        var otherEntities = new ArrayList<EntityCandidate>();
        double border = entityPickBorder(profile.client()) + entityHitboxMargin(player);
        var eyes = input.eyeHeights();
        double blockRange = pickRange(player, PickProfile.CROSSHAIR);
        double entityRange = profile.usesLegacyCrosshair() ? legacyEntityRange(player) : input.range();
        double candidateRange = profile.usesModernSelection() || profile.usesLegacyCrosshair()
                ? Math.max(blockRange, entityRange) : entityRange;
        if (collectGeometry) {
            var target = entities.getEntity(id);
            var remote = profile.nativeModern() && target != null && target.type == EntityTypes.PLAYER
                    ? entities.playerPickPositions.bounds(id, target.getUuid()) : null;
            var confirmedPlayer = playerCandidate(player, id, target, remote);
            if ((profile.usesModernSelection() || profile.client().isNewerThanOrEquals(ClientVersion.V_1_19_4))
                    && target != null && target.type == EntityTypes.INTERACTION) {
                var candidate = interactionCandidate(player, id, incomplete);
                if (candidate != null) otherEntities.add(candidate);
            } else if (confirmedPlayer != null) {
                otherEntities.add(confirmedPlayer);
            } else if (remote != null) {
                otherEntities.add(envelopeCandidate(id, remote));
            } else if (profile.nativeModern() && target != null && target.type == EntityTypes.PLAYER) {
                incomplete.add(RaycastCompleteness.ENTITY_INTERPOLATION_UNVERIFIED);
                if (shadowLog && !input.boxes.isEmpty())
                    otherEntities.add(new EntityCandidate(id, input.boxes, input.envelope, border, false, null));
            } else if (profile.usesModernSelection() && target != null) {
                var candidate = nativeEntityCandidate(player, id, target, incomplete);
                if (candidate != null) otherEntities.add(candidate);
            } else if (profile.usesModernSelection()) {
                // Remote pick positions can diverge from packet interpolation after client-side movement.
                incomplete.add(RaycastCompleteness.ENTITY_INTERPOLATION_UNVERIFIED);
                if (shadowLog && !input.boxes.isEmpty())
                    otherEntities.add(new EntityCandidate(id, input.boxes, input.envelope, border, false,
                            shadowPickPose(player, id, target)));
            } else if (input.boxes.isEmpty()) {
                incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
            } else {
                otherEntities.add(new EntityCandidate(id, input.boxes, input.envelope, border));
            }
            if (!otherEntities.isEmpty()) {
                var prevOrigin = previousOrigin(player, input.origin());
                double collectRange = prevOrigin == null ? candidateRange : candidateRange + input.origin().distance(prevOrigin);
                collectEntities(player, profile, input.origin(), collectRange, eyes, border, id, otherEntities, incomplete);
            }
        }
        var held = player.inventory.getItemInHand(hand).getType().getPlacedType();
        var context = RaycastContext.capture(player, profile, hand, held, entityRange,
                blockRange, incomplete, input.origin(), eyes, input.actionFrame(), input.looks());
        if (otherEntities.isEmpty() || !shadowLog && NativeEntityPick.geometryUnverified(incomplete))
            return Query.unobserved(context, null, id);
        return observe(context, BlockSnapshot.capture(player, context, null, PickProfile.CROSSHAIR),
                null, otherEntities, id, true, null, input.origin(), previousOrigin(player, input.origin()));
    }

    static double entityPickBorder(ClientVersion client) {
        return client.isOlderThan(ClientVersion.V_1_9) ? 0.1f : 0;
    }

    private static Pose shadowPickPose(PlayerData player, int id, PacketEntity entity) {
        if (player.getClientVersion() != ClientVersion.V_1_21_4) return null;
        var tracker = player.compensatedEntities.serverPositionsMap.get(id);
        if (entity == null || entity.riding != null || entity.isDead || tracker == null || !tracker.isSpawnConfirmed())
            return null;
        // Crystals have a fixed 2×2 pick box; beam and base metadata do not resize it.
        if (entity.type == EntityTypes.END_CRYSTAL) return Pose.STANDING;
        if (entity.type != EntityTypes.PLAYER || entity.getAttributeValue(Attributes.SCALE) != 1) return null;
        var picks = player.compensatedEntities.playerPicks;
        var mode = picks.mode(id, entity.getUuid());
        var bounds = player.compensatedEntities.playerPickPositions.bounds(id, entity.getUuid());
        return mode == null || mode == GameMode.SPECTATOR || bounds == null ? null : playerPose(bounds.pose());
    }

    static Pose playerPose(EntityPose pose) {
        if (pose == null) return null;
        return switch (pose) {
            case STANDING -> Pose.STANDING;
            case CROUCHING -> Pose.CROUCHING;
            case SWIMMING, FALL_FLYING, SPIN_ATTACK -> Pose.SWIMMING;
            default -> null;
        };
    }

    private static EntityCandidate interactionCandidate(PlayerData player, int id, Set<RaycastCompleteness> incomplete) {
        var pick = player.compensatedEntities.interactionPicks.confirmedBox(id);
        if (pick == null) {
            incomplete.add(RaycastCompleteness.ENTITY_SHAPE_UNVERIFIED);
            return null;
        }
        return new EntityCandidate(id, pick.stationary() ? List.of(pick.bounds()) : List.of(), pick.bounds(),
                0, pick.stationary(), null, pick.stationary() ? pick.position() : null);
    }

    private static EntityCandidate playerCandidate(PlayerData player, int id, PacketEntity entity, PlayerPickPositions.Bounds bounds) {
        if (bounds == null || bounds.stationary() == null) return null;
        var state = player.compensatedEntities.playerPicks;
        var mode = state.mode(id, entity.getUuid());
        var pose = playerPose(bounds.pose());
        if (mode == null || mode == GameMode.SPECTATOR || pose == null) return null;
        var p = bounds.stationary();
        double half = pose.width / 2;
        var box = new SimpleCollisionBox(p.x - half, p.y, p.z - half, p.x + half, p.y + pose.height, p.z + half);
        return new EntityCandidate(id, List.of(box), box, 0, true, null, p);
    }

    private static EntityCandidate envelopeCandidate(int id, PlayerPickPositions.Bounds bounds) {
        return new EntityCandidate(id, List.of(), bounds.envelope(), 0, false, null);
    }

    private static EntityCandidate nativeEntityCandidate(PlayerData player, int id, PacketEntity entity,
                                                         Set<RaycastCompleteness> incomplete) {
        var range = player.compensatedEntities.entityPickPositions.range(id);
        var current = entity.getPossibleCollisionBoxes();
        var base = entity.trackedServerPosition.getPos();
        var envelope = player.compensatedEntities.entityPickPositions.envelope(id, current, base);
        if (range == null || envelope == null) {
            var boxes = new ArrayList<SimpleCollisionBox>(4);
            if (!entity.collectMovementBoxes(boxes)) {
                incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
                return null;
            }
            return new EntityCandidate(id, boxes, current, 0, false, null);
        }
        if (!range.stationary()) return new EntityCandidate(id, List.of(), envelope, 0, false, null);
        var boxes = new ArrayList<SimpleCollisionBox>(4);
        if (!entity.collectMovementBoxes(boxes)) {
            incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
            return null;
        }
        return new EntityCandidate(id, boxes, envelope, 0, true, null);
    }

    private static void collectEntities(PlayerData player, RaycastContext.Profile profile, Vector3d origin, double range,
                                        double[] eyes, double border, int except,
                                        List<EntityCandidate> candidates, Set<RaycastCompleteness> incomplete) {
        var entities = player.compensatedEntities;
        if (entities.entityMap.size() > QUERY_BUDGET || entities.serverPositionsMap.size() > QUERY_BUDGET) {
            incomplete.add(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
            return;
        }
        if (player.movementReceipts.hasUnconfirmedEntityMembership() || !entities.entitiesRemovedThisTick.isEmpty())
            incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
        boolean nativePick = profile.usesModernSelection();
        for (var entry : entities.serverPositionsMap.int2ObjectEntrySet()) {
            var type = entry.getValue().getEntityType();
            if ((nativePick ? !NativeEntityPick.cannotPick(player, type) : type != EntityTypes.ITEM)
                    && (!entry.getValue().isSpawnConfirmed() || !entities.entityMap.containsKey(entry.getIntKey()))) {
                incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
                break;
            }
        }
        int remaining = QUERY_BUDGET;
        double eyeOffset = Math.abs(player.getEyeHeight());
        for (double eye : eyes) eyeOffset = Math.max(eyeOffset, Math.abs(eye));
        double broadphaseRange = range + border + eyeOffset + player.getMovementThreshold() * Math.sqrt(3);
        for (var entry : entities.entityMap.int2ObjectEntrySet()) {
            var other = entry.getValue();
            if (entry.getIntKey() == except || other == entities.self) continue;
            if (nativePick && other.type == EntityTypes.PLAYER
                    && entities.playerPicks.mode(entry.getIntKey(), other.getUuid()) == GameMode.SPECTATOR) continue;
            if (nativePick) {
                if (NativeEntityPick.cannotPick(player, other.type)) continue;
                if (other.type == EntityTypes.INTERACTION) {
                    var candidate = interactionCandidate(player, entry.getIntKey(), incomplete);
                    if (candidate != null && distanceTo(candidate.envelope, origin, 0) <= broadphaseRange) {
                        if (--remaining < 0) {
                            incomplete.add(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
                            break;
                        }
                        candidates.add(candidate);
                    }
                    continue;
                }
                if (other.type == EntityTypes.PLAYER) {
                    int id = entry.getIntKey();
                    var bounds = entities.playerPickPositions.bounds(id, other.getUuid());
                    if (bounds != null && distanceTo(bounds.envelope(), origin, 0) > broadphaseRange) continue;
                    var candidate = playerCandidate(player, id, other, bounds);
                    if (bounds != null) {
                        if (--remaining < 0) {
                            incomplete.add(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
                            break;
                        }
                        candidates.add(candidate != null ? candidate : envelopeCandidate(id, bounds));
                        continue;
                    }
                    if (profile.nativeModern()) {
                        if (distanceTo(other.getPossibleCollisionBoxes(), origin, 0) <= broadphaseRange)
                            incomplete.add(RaycastCompleteness.ENTITY_INTERPOLATION_UNVERIFIED);
                        continue;
                    }
                }
                var candidate = nativeEntityCandidate(player, entry.getIntKey(), other, incomplete);
                if (candidate == null) {
                    if (!shadowLog) return;
                    continue;
                }
                if (distanceTo(candidate.envelope, origin, 0) > broadphaseRange) continue;
                if (--remaining < 0) {
                    incomplete.add(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
                    break;
                }
                candidates.add(candidate);
                continue;
            } else if (other.isDead || !other.canHit()) continue;
            var bounds = other.getPossibleCollisionBoxes();
            if (distanceTo(bounds, origin, 0) > broadphaseRange) continue;
            var otherBoxes = new ArrayList<SimpleCollisionBox>(4);
            if (!other.collectMovementBoxes(otherBoxes)) {
                incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
                continue;
            }
            remaining -= otherBoxes.size();
            if (remaining < 0) {
                incomplete.add(RaycastCompleteness.QUERY_BUDGET_EXHAUSTED);
                break;
            }
            var pose = nativePick ? shadowPickPose(player, entry.getIntKey(), other) : null;
            candidates.add(new EntityCandidate(entry.getIntKey(), otherBoxes, bounds, border, false, pose));
        }
    }

    static final class EntityCandidate {
        private record MovementBox(SimpleCollisionBox bounds, RaycastHit.EntityBox source) {}

        private final int id;
        private final List<MovementBox> boxes;
        private final SimpleCollisionBox envelope;
        private final boolean exact;

        EntityCandidate(int id, List<SimpleCollisionBox> boxes, SimpleCollisionBox envelope, double border) {
            this(id, boxes, envelope, border, true, null);
        }

        EntityCandidate(int id, List<SimpleCollisionBox> boxes, SimpleCollisionBox envelope, double border,
                        boolean positionVerified, Pose pose) {
            this(id, boxes, envelope, border, positionVerified, pose, null);
        }

        private EntityCandidate(int id, List<SimpleCollisionBox> boxes, SimpleCollisionBox envelope, double border,
                                boolean positionVerified, Pose pose, Vector3d position) {
            this.id = id;
            this.exact = positionVerified && boxes.stream().allMatch(box -> box.sameBounds(envelope));
            this.envelope = selectionBox(envelope, border, pose);
            this.boxes = boxes.stream().map(box -> {
                var anchor = position != null ? position :
                        new Vector3d((box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2);
                var b = selectionBox(box, border, pose);
                return new MovementBox(b, new RaycastHit.EntityBox(anchor, b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ));
            }).toList();
        }

        private static SimpleCollisionBox selectionBox(SimpleCollisionBox original, double border, Pose pose) {
            var box = original.copy();
            // The interpolation envelope includes the vertical travel as well as the standing height.
            if (pose != null && pose != Pose.STANDING) box.maxY = box.maxY - Pose.STANDING.height + pose.height;
            return box.expand(border);
        }
    }

    public static final class BlockEvidence {
        private final PickProfile profile;
        private final Vector3i target;
        private final BlockFace face;
        private final BlockFace matchFace;
        private final RaycastDecision received;
        private Query replaySource;
        private RaycastDecision result;

        BlockEvidence(PickProfile profile, Vector3i target, BlockFace face, BlockFace matchFace, Query query) {
            this.profile = profile;
            this.target = target;
            this.face = face;
            this.matchFace = matchFace;
            var initial = matchBlock(query, target, matchFace);
            if (!initial.definiteMatch() && query.canInterpolateOrigin()) {
                var extended = query.withInterpolatedOrigins(!profile.itemUse);
                if (extended != query) {
                    query = extended;
                    initial = matchBlock(query, target, matchFace);
                }
            }
            this.received = initial;
            this.result = received;
            this.replaySource = query.canReplay(received) ? query : null;
        }

        public RaycastDecision received() {
            return received;
        }

        public boolean canReplay() {
            return replaySource != null;
        }

        public RaycastContext context() {
            return received.context();
        }

        public RaycastDecision result() {
            return result;
        }

        // Prediction and the check share one action. An early prediction flush has no turn to consume.
        public RaycastDecision resolve(RaycastContext.Turn turn) {
            if (turn != null && canReplay() && !received.definiteMatch()) {
                var replay = replay(turn.frame(), turn.client(), turn.look());
                replaySource = null;
                if (replay != null) result = replay;
            }
            return result;
        }

        public RaycastDecision replay(RaycastContext.Frame boundary, ClientVersion client, RaycastContext.Look look) {
            var query = replaySource == null ? null : replaySource.replay(boundary, client, look, !profile.itemUse);
            if (query == null) return null;
            return query.observations == replaySource.observations ? summarize(query, received.samples())
                    : matchBlock(query, target, matchFace);
        }
    }

    public static final class EntityEvidence {
        private final Vector3d declaredPoint;
        private final RaycastDecision received;
        private Query replaySource;
        private RaycastDecision result;

        EntityEvidence(Query query, Vector3d declaredPoint) {
            this.declaredPoint = declaredPoint;
            var initial = matchEntity(query, query.entityTarget, declaredPoint);
            if (!initial.definiteMatch() && query.canInterpolateOrigin()) {
                var extended = query.withInterpolatedOrigins(true);
                if (extended != query) {
                    query = extended;
                    initial = matchEntity(query, query.entityTarget, declaredPoint);
                }
            }
            received = initial;
            result = received;
            replaySource = query.canReplay(received) ? query : null;
        }

        public RaycastDecision received() {
            return received;
        }

        public boolean canReplay() {
            return replaySource != null;
        }

        public RaycastDecision result() {
            return result;
        }

        public RaycastDecision resolve(RaycastContext.Turn turn) {
            if (turn != null && canReplay() && !received.definiteMatch()) {
                var replay = replay(turn.frame(), turn.client(), turn.look());
                replaySource = null;
                if (replay != null) result = replay;
            }
            return result;
        }

        public RaycastDecision replay(RaycastContext.Frame boundary, ClientVersion client, RaycastContext.Look look) {
            var query = replaySource == null ? null : replaySource.replay(boundary, client, look, true);
            if (query == null) return null;
            return query.observations == replaySource.observations ? summarize(query, received.samples())
                    : matchEntity(query, query.entityTarget, declaredPoint);
        }
    }

    public static void log(BlockEvidence evidence) {
        log(evidence, evidence.received(), "receive");
    }

    public static void log(BlockEvidence evidence, RaycastDecision decision, String phase) {
        LogUtil.info("Raycast actionId=" + decision.actionOrdinal() + " profile=" + evidence.context().profile()
                + " subtype=" + evidence.profile + " phase=" + phase + " target=" + evidence.target + " face=" + evidence.face
                + " result=" + decision.result() + " outcomes=" + decision.outcomes()
                + " incomplete=" + decision.incomplete() + " positionReported="
                + decision.context().frame().positionReported() + " allowance=" + decision.context().positionAllowance()
                + " metrics=" + decision.metrics());
    }

    public static BlockEvidence captureDiggingStart(PlayerData player, StateType heldItem, Vector3i target, BlockFace face) {
        var query = captureBlockQuery(player, RaycastContext.Action.BLOCK_BREAK, InteractionHand.MAIN_HAND,
                heldItem, target, PickProfile.BREAK);
        return new BlockEvidence(PickProfile.BREAK, target, face, null, query);
    }

    public static BlockHitResult pickBlock(PlayerData player, PickProfile profile, InteractionHand hand, StateType held,
                                           Vector3i expectedPosition, BlockFace expectedFace) {
        var query = captureBlockQuery(player, RaycastContext.Action.BLOCK_PLACE, hand, held, expectedPosition, profile);
        var snapshot = query.world;
        var primary = expectedPosition == null ? pickBlockObservation(query) : null;
        var block = primary instanceof RaycastHit.Block hit ? hit : null;
        Vector3i target = expectedPosition != null ? expectedPosition : block != null ? block.position() : null;
        BlockFace face = expectedFace != null ? expectedFace : block != null ? block.face() : null;
        var owner = snapshot.owners.get(target);
        boolean checkFace = expectedPosition == null || owner != null && profile.checksFace(owner.type() == null
                ? WrappedBlockState.getByGlobalId(CompensatedWorld.blockVersion, owner.state(), false).getType()
                : owner.type());
        var evidence = new BlockEvidence(profile, target, face, checkFace ? face : null, query);
        return BlockHitResult.from(evidence, evidence.received());
    }

    private record Selection(RaySegment ray, RaySegment fullRay, RaycastHit hit, BlockObservation block, List<RaycastHit> targetIntersections,
                             RaycastHit rangeRejected) {}

    public static final class Query {
        private final RaycastContext context;
        private final BlockSnapshot world;
        private final Vector3i target;
        private final int entityTarget;
        private final List<Selection> observations;
        private final List<EntityCandidate> entities;
        private final int cells;
        private final int boxTests;
        private final long queryNanos;
        private final long queryBytes;
        private final Vector3d origin;
        private final Vector3d previousOrigin;

        private static Query unobserved(RaycastContext context, Vector3i target, int entityTarget) {
            return new Query(context, new BlockSnapshot(), target, List.of(), List.of(), entityTarget, 0, 0, 0, -1, null, null);
        }

        private Query(RaycastContext context, BlockSnapshot world, Vector3i target, List<Selection> observations,
                      List<EntityCandidate> entities, int entityTarget, int cells, int boxTests, long queryNanos, long queryBytes,
                      Vector3d origin, Vector3d previousOrigin) {
            this.context = context;
            this.world = world;
            this.target = target;
            this.observations = List.copyOf(observations);
            this.entities = List.copyOf(entities);
            this.entityTarget = entityTarget;
            this.cells = cells;
            this.boxTests = boxTests;
            this.queryNanos = queryNanos;
            this.queryBytes = queryBytes;
            this.origin = origin;
            this.previousOrigin = previousOrigin;
        }

        private boolean canInterpolateOrigin() {
            return origin != null && previousOrigin != null && !observations.isEmpty()
                    && world.failure == null && !context.looks().isEmpty();
        }

        // Clients call Entity.getPositionEyes(renderPartialTicks) along [prevPos, pos] for crosshair picks.
        private Query withInterpolatedOrigins(boolean crosshair) {
            double dist = origin.distance(previousOrigin);
            int steps = Math.min(4, Math.max(1, (int) Math.ceil(dist / 0.15)));
            var eyeOffsets = new ArrayList<Double>(2);
            for (var ray : context.candidates()) {
                double eye = ray.start().y - origin.y;
                if (!eyeOffsets.contains(eye)) eyeOffsets.add(eye);
            }
            if (eyeOffsets.isEmpty()) return this;

            var currentLook = context.looks().get(0);
            var previousLook = context.looks().size() > 1 ? context.looks().get(1) : currentLook;
            double maxRange = Math.max(context.range(), context.blockRange());
            var extra = new ArrayList<RaySegment>(steps * eyeOffsets.size() * 2);
            for (int step = 0; step < steps; step++) {
                double p = (double) step / steps;
                double x = previousOrigin.x + (origin.x - previousOrigin.x) * p;
                double y = previousOrigin.y + (origin.y - previousOrigin.y) * p;
                double z = previousOrigin.z + (origin.z - previousOrigin.z) * p;
                var starts = new ArrayList<Vector3d>(eyeOffsets.size());
                for (double eye : eyeOffsets) starts.add(new Vector3d(x, y + eye, z));
                var stepLooks = new ArrayList<RaycastContext.Look>(2);
                stepLooks.add(currentLook);
                if (!previousLook.equals(currentLook)) {
                    var lerped = RaycastContext.lerpLook(previousLook, currentLook, p);
                    if (!lerped.equals(currentLook)) stepLooks.add(lerped);
                }
                extra.addAll(RaycastContext.rays(context.profile().client(), context.frame().vanillaMath(),
                        starts, maxRange, stepLooks));
            }
            if (extra.isEmpty()) return this;
            var next = context.withAdditionalRays(extra);
            world.extend(next, context.candidates().size());
            if (world.uncertainSelectionItem) next = next.withReason(RaycastCompleteness.HELD_ITEM_UNCERTAIN);
            return observe(next, world, target, entities, entityTarget, crosshair, this, origin, previousOrigin);
        }

        private boolean canReplay(RaycastDecision received) {
            var reasons = received.context().incomplete();
            if (observations.isEmpty() || world.failure != null
                    || context.profile().action() == RaycastContext.Action.CROSSHAIR) return false;
            return shadowLog || reasons.stream().allMatch(reason ->
                    reason == RaycastCompleteness.ACTION_LOOK_UNOBSERVED || reason == RaycastCompleteness.UNREPORTED_POSITION);
        }

        private Query replay(RaycastContext.Frame boundary, ClientVersion client, RaycastContext.Look look, boolean crosshair) {
            var next = context.withFollowingLook(boundary, client, look);
            if (next == context) return null;
            if (next.candidates().size() == context.candidates().size()) {
                return new Query(next, world, target, observations, entities, entityTarget, cells, boxTests, queryNanos, queryBytes,
                        origin, previousOrigin);
            }
            world.extend(next, context.candidates().size());
            if (world.uncertainSelectionItem) next = next.withReason(RaycastCompleteness.HELD_ITEM_UNCERTAIN);
            return observe(next, world, target, entities, entityTarget, crosshair, this, origin, previousOrigin);
        }
    }

    private static Vector3d previousOrigin(PlayerData player, Vector3d origin) {
        if (player.inVehicle() || player.packetStateData.lastPacketWasTeleport
                || !player.getSetbackTeleportUtil().pendingTeleports.isEmpty()) return null;
        var previous = new Vector3d(player.lastX, player.lastY, player.lastZ);
        double distSq = origin.distanceSquared(previous);
        return distSq > 1e-10 && distSq <= 4.0 ? previous : null;
    }

    public static Query captureBlockQuery(PlayerData player, RaycastContext.Action action, InteractionHand hand, StateType held, Vector3i target,
                                          PickProfile profile) {
        double blockRange = pickRange(player, profile);
        var origin = new Vector3d(player.x, player.y, player.z);
        var prevOrigin = !profile.itemUse && action != RaycastContext.Action.CROSSHAIR ? previousOrigin(player, origin) : null;
        var eyes = player.getPossibleEyeHeights();
        var candidates = new ArrayList<EntityCandidate>();
        var incomplete = EnumSet.noneOf(RaycastCompleteness.class);
        if (profile.itemUse && (!player.inventory.isPacketInventoryActive || !player.placeUseItemPackets.isEmpty())) {
            incomplete.add(RaycastCompleteness.WORLD_SNAPSHOT_INCOMPLETE);
        }
        var versionProfile = RaycastContext.Profile.of(player, action);
        boolean collectGeometry = shadowLog || versionProfile.incomplete().isEmpty();
        // Item use performs its own block/fluid raycast. A use-on or digging action originates at the crosshair.
        double entityRange = blockRange;
        if (!profile.itemUse) {
            entityRange = entityInteractionRange(player);
            boolean legacy = versionProfile.usesLegacyCrosshair();
            if (legacy) entityRange = legacyEntityRange(player);
            double border = legacy ? .1f : action != RaycastContext.Action.BLOCK_BREAK
                    && player.getClientVersion().isOlderThan(ClientVersion.V_1_9) ? .1 : 0;
            double candidateRange = versionProfile.usesModernSelection() || legacy ? Math.max(blockRange, entityRange) : entityRange;
            if (prevOrigin != null) candidateRange += origin.distance(prevOrigin);
            if (collectGeometry)
                collectEntities(player, versionProfile, origin, candidateRange, eyes, border, -1, candidates, incomplete);
        }
        var context = RaycastContext.capture(player, versionProfile, hand, held, entityRange,
                blockRange, incomplete, origin, eyes, RaycastContext.Frame.of(player), null);
        if (!collectGeometry || !shadowLog && NativeEntityPick.geometryUnverified(incomplete))
            return Query.unobserved(context, target, -1);
        return observe(context, BlockSnapshot.capture(player, context, target, profile), target, candidates, -1, !profile.itemUse,
                null, origin, prevOrigin);
    }

    static Query observe(RaycastContext context, BlockSnapshot snapshot, Vector3i target,
                         List<EntityCandidate> entities, int entityTarget, boolean crosshair) {
        if (snapshot.uncertainSelectionItem) context = context.withReason(RaycastCompleteness.HELD_ITEM_UNCERTAIN);
        return observe(context, snapshot, target, entities, entityTarget, crosshair, null, null, null);
    }

    private static Query observe(RaycastContext context, BlockSnapshot snapshot, Vector3i target,
                                 List<EntityCandidate> entities, int entityTarget, boolean crosshair, Query replaySource,
                                 Vector3d origin, Vector3d previousOrigin) {
        long start = !shadowLog ? 0 : replaySource == null ? snapshot.started : System.nanoTime();
        long allocated = !shadowLog ? -1 : replaySource == null ? snapshot.allocated : Allocations.current();
        boolean modernClip = context.profile().usesModernSelection();
        boolean rangeAfterSelection = crosshair && modernClip;
        boolean legacy = context.profile().usesLegacyCrosshair();
        var order = legacy ? OwnerOrder.LEGACY : modernClip ? OwnerOrder.VANILLA_DDA : OwnerOrder.PROVISIONAL;
        var scratch = new RaySegment.Scratch(modernClip);
        boolean modernInside = context.profile().client().isNewerThanOrEquals(ClientVersion.V_1_13);
        var observations = new ArrayList<Selection>(context.candidates().size());
        var trace = snapshot.new Trace(scratch, target, modernInside, order);
        var replayVisits = new int[1];
        if (replaySource != null) {
            observations.addAll(replaySource.observations);
        }
        boolean entityAction = context.profile().action() == RaycastContext.Action.ENTITY_ATTACK
                || context.profile().action() == RaycastContext.Action.ENTITY_INTERACT;
        int firstRay = replaySource == null ? 0 : replaySource.context.candidates().size();
        for (int i = firstRay; i < context.candidates().size(); i++) {
            var candidate = context.candidates().get(i);
            var blockRay = rangeAfterSelection ? candidate : context.atRange(candidate, context.blockRange());
            var failure = replaySource == null ? null : snapshot.coverage(context, candidate, replayVisits);
            var entityRay = rangeAfterSelection || legacy ? candidate : context.atRange(candidate, context.range());
            int fluidCaches = failure == null && snapshot.failure == null ? snapshot.fluidCaches : 0;
            for (int cacheMask = 0; cacheMask <= fluidCaches; cacheMask++) {
                if ((cacheMask & ~fluidCaches) != 0) continue;
                var block = failure == null ? trace.cast(blockRay, cacheMask)
                        : BlockSnapshot.failedTrace(failure);
                List<RaycastHit> intersections = entityAction ? new ArrayList<>(2)
                        : block.target() == null ? List.of() : List.of(block.target().hit());
                var clip = entityRay;
                if (rangeAfterSelection && !entities.isEmpty() && block.selected() instanceof RaycastHit.Block hit) {
                    // GameRenderer uses the original look vector at the shorter block distance.
                    if (context.looks().isEmpty() || previousOrigin != null) {
                        double len = entityRay.length();
                        clip = len > 0 ? new RaySegment(entityRay.start(), entityRay.pointAt(hit.distance() / len))
                                : new RaySegment(entityRay.start(), hit.point());
                    } else {
                        int lookIndex = i * context.looks().size() / context.candidates().size();
                        var look = RaycastContext.direction(context.profile().client(), context.frame().vanillaMath(),
                                context.looks().get(lookIndex));
                        clip = new RaySegment(entityRay.start(), entityRay.start().add(look.multiply(hit.distance())));
                    }
                }
                var winner = entities.isEmpty() ? block.selected() : select(entityRay, clip, block.selected(), entities, scratch,
                        context.positionAllowance(), entityTarget, intersections, rangeAfterSelection || legacy,
                        legacy ? block.legacyMissLimitSquared() : Double.POSITIVE_INFINITY);
                var hit = rangeAfterSelection ? filterWinner(winner, candidate.start(), context.blockRange(), context.range())
                        : legacy && winner instanceof RaycastHit.Entity entity && entity.distance() > context.range() ? MISS : winner;
                observations.add(new Selection(entityAction ? entityRay : blockRay, candidate, hit, block,
                        intersections, hit == winner ? null : winner));
            }
        }
        return new Query(context, snapshot, target, observations, entities, entityTarget,
                trace.cells + (replaySource == null ? 0 : replaySource.cells),
                scratch.clips() + (replaySource == null ? 0 : replaySource.boxTests),
                shadowLog ? System.nanoTime() - start + (replaySource == null ? 0 : replaySource.queryNanos) : 0,
                allocated < 0 ? -1 : Allocations.current() - allocated + (replaySource == null ? 0 : replaySource.queryBytes),
                origin, previousOrigin);
    }

    static RaycastHit filterWinner(RaycastHit winner, Vector3d origin, double blockRange, double entityRange) {
        if (winner instanceof RaycastHit.Block block && block.point().distanceSquared(origin) >= blockRange * blockRange
                || winner instanceof RaycastHit.Entity entity && entity.point().distanceSquared(origin) >= entityRange * entityRange) return MISS;
        return winner;
    }

    static RaycastHit pickBlockObservation(Query query) {
        var context = query.context;
        var blocks = query.observations;
        if (blocks.isEmpty()) return ambiguous(List.of(), RaycastCompleteness.TIME_OR_ORIGIN_INCOMPLETE);
        var first = blocks.get(0).hit();
        var observations = new LinkedHashSet<RaycastHit>();
        var incomplete = reasons(context);
        for (var block : blocks) {
            if (block.hit() instanceof RaycastHit.Ambiguous ambiguous) {
                observations.addAll(ambiguous.candidates());
                incomplete.addAll(ambiguous.incomplete());
            } else observations.add(block.hit());
        }
        // Bucket and lily-pad prediction use the chosen owner and face; the precise point can vary.
        double allowance = context.positionAllowance();
        boolean stable = first instanceof RaycastHit.Block block && blocks.stream().allMatch(candidate ->
                candidate.hit() instanceof RaycastHit.Block other && block.position().equals(other.position())
                        && block.face() == other.face() && block.stateId() == other.stateId() && block.inside() == other.inside()
                        && Integer.bitCount(candidate.block().selectedFaces()) == 1
                        && (allowance == 0 || query.world.stableBlockHit(candidate.ray(), other, allowance + TIE_DISTANCE,
                                context.blockRange(), query.entities)));
        if (stable && context.profile().nativeModern() && allowance > 0)
            incomplete.remove(RaycastCompleteness.UNREPORTED_POSITION);
        stable |= allowance == 0 && observations.stream().allMatch(MISS::equals);
        if (stable && incomplete.isEmpty()) return first;
        if (!stable) incomplete.add(RaycastCompleteness.AMBIGUOUS_SELECTION);
        return new RaycastHit.Ambiguous(List.copyOf(observations), incomplete);
    }

    public static double entityInteractionRange(PlayerData player) {
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_11)) {
            var attackRange = player.inventory.getHeldItem().getComponentOr(ComponentTypes.ATTACK_RANGE, null);
            if (attackRange != null) {
                return player.gamemode == GameMode.CREATIVE ? attackRange.getMaxCreativeRange() : attackRange.getMaxRange();
            }
        }
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_20_5) && player.gamemode == GameMode.CREATIVE) {
            return 5.0;
        }
        return player.compensatedEntities.self.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
    }

    public static double entityHitboxMargin(PlayerData player) {
        if (player.getClientVersion().isNewerThanOrEquals(ClientVersion.V_1_21_11)) {
            var attackRange = player.inventory.getHeldItem().getComponentOr(ComponentTypes.ATTACK_RANGE, null);
            if (attackRange != null) {
                return attackRange.getHitboxMargin();
            }
        }
        return 0.0;
    }

    private static double pickRange(PlayerData player, PickProfile profile) {
        if (profile.itemUse && player.getClientVersion().isOlderThan(ClientVersion.V_1_20_5)) return 5;
        if (player.getClientVersion().isOlderThan(ClientVersion.V_1_20_5)) {
            return player.gamemode == GameMode.CREATIVE ? 5 : 4.5;
        }
        return player.compensatedEntities.self.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE);
    }

    private static double legacyEntityRange(PlayerData player) {
        return player.gamemode == GameMode.CREATIVE ? 6 : 3;
    }

    private static CollisionBox selectionShape(PlayerData player, RaycastContext context, PickProfile profile, StateType selectionItem,
                                                WrappedBlockState block, int x, int y, int z) {
        if (block.getType().isAir() || profile == PickProfile.POUR_BUCKET
                && context.profile().client().isOlderThan(ClientVersion.V_1_13)
                && CollisionData.getData(block.getType()).getMovementCollisionBox(player,
                context.profile().client(), block, x, y, z).isNull()) return null;
        if (context.profile().usesModernSelection()) {
            if (block.getType() == StateTypes.WATER || block.getType() == StateTypes.LAVA) return null;
            var shape = BlockSelectionShapes.outline(block, selectionItem, x, y, z);
            if (shape != null) return shape;
        }
        return profile.legacyInteractionShape && context.profile().client().isOlderThan(ClientVersion.V_1_13)
                ? MovementBlockShapes.interaction(player, selectionItem, block, x, y, z)
                : MovementBlockShapes.selection(player, selectionItem, block, x, y, z);
    }

    private static FluidShape fluidShape(PlayerData player, PickProfile profile, WrappedBlockState state, int x, int y, int z) {
        if (!profile.fluidSources) return null;
        var client = player.getClientVersion();
        boolean water = Materials.isWaterSource(client, state);
        boolean lava = state.getType() == StateTypes.LAVA && state.getLevel() == 0;
        if (!water && !lava) return null;
        if (RaycastContext.Profile.usesModernSelection(client)) return cachedSourceShape(x, y, z, lava);
        double height = client.isOlderThan(ClientVersion.V_1_13) ? 1
                : water ? player.compensatedWorld.getWaterFluidLevelAt(x, y, z)
                : player.compensatedWorld.getLavaFluidLevelAt(x, y, z);
        return new FluidShape(new SimpleCollisionBox(x, y, z, x + 1, y + height, z + 1), null, 0);
    }

    static FluidShape cachedSourceShape(int x, int y, int z, boolean lava) {
        // A client's first shape lookup caches one height for all occurrences of each source state.
        return new FluidShape(new SimpleCollisionBox(x, y, z, x + 1, y + (double) (8 / 9f), z + 1),
                new SimpleCollisionBox(x, y, z), lava ? LAVA_CACHE : WATER_CACHE);
    }

    public static RaycastHit pick(Query query) {
        var hits = new LinkedHashSet<RaycastHit>();
        var incomplete = reasons(query.context);
        for (var selection : query.observations) {
            var hit = selection.hit();
            if (hit instanceof RaycastHit.Ambiguous uncertain) {
                incomplete.addAll(uncertain.incomplete());
                hits.addAll(uncertain.candidates());
            } else if (hit instanceof RaycastHit.Block block && Integer.bitCount(selection.block().selectedFaces()) > 1) {
                incomplete.add(RaycastCompleteness.AMBIGUOUS_SELECTION);
                int faces = selection.block().selectedFaces();
                for (var face : BlockFace.values()) {
                    if ((faces & (1 << face.ordinal())) != 0)
                        hits.add(new RaycastHit.Block(block.position(), face, block.point(), block.distance(), block.stateId(), block.inside()));
                }
            } else {
                hits.add(hit);
            }
        }
        if (incomplete.isEmpty() && hits.size() == 1) return hits.iterator().next();
        if (incomplete.isEmpty()) incomplete.add(RaycastCompleteness.AMBIGUOUS_SELECTION);
        return new RaycastHit.Ambiguous(List.copyOf(hits), incomplete);
    }

    public static RaycastHit pick(PlayerData player) {
        var held = player.inventory.getHeldItem().getType().getPlacedType();
        return pick(captureBlockQuery(player, RaycastContext.Action.CROSSHAIR, InteractionHand.MAIN_HAND,
                held, null, PickProfile.CROSSHAIR));
    }

    public static RaycastDecision matchBlock(Query query, BlockFace face) {
        return matchBlock(query, query.target, face);
    }

    public static RaycastDecision matchBlock(Query query) {
        return matchBlock(query, null);
    }

    private static RaycastDecision matchBlock(Query query, Vector3i target, BlockFace face) {
        var context = query.context;
        var snapshot = query.world;
        var candidates = query.observations;
        var owner = snapshot.owners.get(target);
        var samples = new ArrayList<RaycastDecision.Sample>(candidates.size());
        double allowance = context.positionAllowance();
        for (var candidate : candidates) {
            var observation = candidate.block();
            var ray = candidate.ray();
            var selection = candidate.hit();
            RaycastDecision.Result outcome;
            if (selection instanceof RaycastHit.Ambiguous uncertain) {
                outcome = uncertain.candidates().stream().anyMatch(choice -> choice instanceof RaycastHit.Block block
                        && (target == null || target.equals(block.position())))
                        ? RaycastDecision.Result.POSSIBLE_HIT : RaycastDecision.Result.UNKNOWN;
            } else if (selection instanceof RaycastHit.Block block) {
                if (target == null) {
                    outcome = RaycastDecision.Result.POSSIBLE_HIT;
                } else if (!block.position().equals(target)) {
                    outcome = observation.target() != null && block.distance() + TIE_DISTANCE < observation.target().hit().distance()
                            ? RaycastDecision.Result.OCCLUDED : RaycastDecision.Result.WRONG_TARGET;
                } else if (face != null && Integer.bitCount(observation.selectedFaces()) > 1) {
                    outcome = RaycastDecision.Result.POSSIBLE_HIT;
                } else {
                    outcome = face == null || block.face() == face ? RaycastDecision.Result.MATCH : RaycastDecision.Result.WRONG_FACE;
                }
            } else if (selection instanceof RaycastHit.Entity) {
                outcome = RaycastDecision.Result.WRONG_TARGET;
            } else if (candidate.rangeRejected() instanceof RaycastHit.Block block && block.position().equals(target)) {
                outcome = RaycastDecision.Result.OUT_OF_RANGE;
            } else {
                outcome = snapshot.hasShape(target) && snapshot.distanceTo(target, ray.start(), allowance) > context.blockRange()
                        ? RaycastDecision.Result.OUT_OF_RANGE : RaycastDecision.Result.MISS;
            }
            if (outcome == RaycastDecision.Result.OUT_OF_RANGE && owner != null && !owner.verifiedShape())
                outcome = RaycastDecision.Result.UNKNOWN;
            boolean stableOrigin = allowance == 0;
            if (allowance > 0 && owner != null && (outcome == RaycastDecision.Result.MATCH
                    || outcome == RaycastDecision.Result.WRONG_FACE) && selection instanceof RaycastHit.Block block) {
                stableOrigin = Integer.bitCount(observation.selectedFaces()) == 1 && snapshot.stableBlockHit(ray, block,
                        allowance + TIE_DISTANCE, context.blockRange(), query.entities);
                if (!stableOrigin) outcome = RaycastDecision.Result.POSSIBLE_HIT;
            } else if (outcome != RaycastDecision.Result.MATCH && allowance > 0 && owner != null) {
                var fluid = owner.fluid() == null ? null : owner.fluid().bounds();
                stableOrigin = stableFailure(query, candidate, outcome, owner.shape(), fluid,
                        !owner.overhang() && fluid == null && owner.shape() instanceof SimpleCollisionBox box ? box : null,
                        context.blockRange(), allowance + TIE_DISTANCE);
                if (!stableOrigin) {
                    if (RaycastDecision.isDefiniteFailure(outcome)
                            && sealedCorner(query, ray, allowance + TIE_DISTANCE, target)) {
                        stableOrigin = true;
                    } else {
                        // If no origin in the position window can hit, the failure does not depend on the unreported position.
                        var admissibleRay = context.atRange(candidate.fullRay(), context.blockRange());
                        if (possibleFromUnreportedOrigin(query, admissibleRay, selection, outcome, owner.shape(), fluid, allowance))
                            outcome = RaycastDecision.Result.POSSIBLE_HIT;
                        else stableOrigin = true;
                    }
                }
            }
            samples.add(new RaycastDecision.Sample(ray, selection, outcome, observation.ownerRank(),
                    observation.selectedFaces(), candidate.targetIntersections(), candidate.rangeRejected(), stableOrigin));
        }
        return summarize(query, samples);
    }

    public static RaycastDecision matchEntity(Query query, int entityId) {
        return matchEntity(query, entityId, null);
    }

    public static RaycastDecision matchEntity(Query query, int entityId, Vector3d declaredPoint) {
        var context = query.context;
        var candidates = query.observations;
        var samples = new ArrayList<RaycastDecision.Sample>(candidates.size());
        var target = query.entities.stream().filter(entity -> entity.id == entityId).findFirst().orElse(null);
        if (candidates.isEmpty()) return new RaycastDecision(RaycastDecision.Result.UNKNOWN, context, List.of(), context.incomplete());
        if (target == null || query.entityTarget != entityId) {
            var incomplete = reasons(context);
            incomplete.add(RaycastCompleteness.ENTITY_CANDIDATES_INCOMPLETE);
            return new RaycastDecision(RaycastDecision.Result.UNKNOWN, context, candidates.stream().map(Selection::hit).toList(), incomplete);
        }
        double allowance = context.positionAllowance();
        for (var candidate : candidates) {
            var ray = candidate.ray();
            var selection = candidate.hit();
            RaycastDecision.Result outcome;
            if (selection instanceof RaycastHit.Ambiguous uncertain) {
                outcome = uncertain.candidates().stream().anyMatch(choice -> choice instanceof RaycastHit.Entity entity
                        && entity.entityId() == entityId)
                        ? RaycastDecision.Result.POSSIBLE_HIT : RaycastDecision.Result.UNKNOWN;
            } else if (selection instanceof RaycastHit.Entity entity) {
                outcome = entity.entityId() == entityId
                        ? pointResult(entity.localPoint(), declaredPoint, target.exact && entity.distance() > 0
                            && allowance == 0)
                        : RaycastDecision.Result.WRONG_TARGET;
            } else if (selection instanceof RaycastHit.Block && !target.boxes.isEmpty()
                    && candidate.targetIntersections().size() == target.boxes.size()) {
                outcome = RaycastDecision.Result.OCCLUDED;
            } else if (selection instanceof RaycastHit.Block) {
                outcome = RaycastDecision.Result.WRONG_TARGET;
            } else if (candidate.rangeRejected() instanceof RaycastHit.Entity entity && entity.entityId() == entityId) {
                outcome = RaycastDecision.Result.OUT_OF_RANGE;
            } else {
                outcome = distanceTo(target.envelope, ray.start(), allowance) > context.range()
                        ? RaycastDecision.Result.OUT_OF_RANGE : RaycastDecision.Result.MISS;
            }
            boolean stableOrigin = allowance == 0;
            if (allowance > 0) {
                double padding = allowance + TIE_DISTANCE;
                if (selection instanceof RaycastHit.Entity hit && hit.entityId() == entityId) {
                    if (stableEntityHit(query, ray, target, padding)) {
                        if (declaredPoint == null) {
                            stableOrigin = true;
                        } else if (pointOutsideOriginWindow(ray, hit, declaredPoint, padding)) {
                            stableOrigin = true;
                            outcome = RaycastDecision.Result.WRONG_TARGET;
                        }
                    }
                    if (!stableOrigin) outcome = RaycastDecision.Result.POSSIBLE_HIT;
                } else if (stableFailure(query, candidate, outcome, target.envelope, null,
                        target.exact ? target.envelope : null, context.range(), padding)) {
                    stableOrigin = true;
                } else if (possibleFromUnreportedOrigin(query, context.atRange(candidate.fullRay(), context.range()),
                        selection, outcome, target.envelope, null, allowance)) {
                    outcome = RaycastDecision.Result.POSSIBLE_HIT;
                }
            }
            samples.add(new RaycastDecision.Sample(ray, selection, outcome, candidate.block().ownerRank(),
                    candidate.block().selectedFaces(), candidate.targetIntersections(), candidate.rangeRejected(), stableOrigin));
        }
        return summarize(query, samples);
    }

    private static boolean stableEntityHit(Query query, RaySegment ray, EntityCandidate target, double padding) {
        if (!target.exact) return false;
        double end = ray.stableEntryEnd(target.envelope, padding);
        return Double.isFinite(end) && end * ray.length() < query.context.range()
                && query.world.clearPrefix(new RaySegment(ray.start(), ray.pointAt(end)), padding,
                    query.entities, null, target.id);
    }

    private static boolean pointOutsideOriginWindow(RaySegment ray, RaycastHit.Entity hit, Vector3d local, double padding) {
        // A translated ray keeps its direction. Any reported hit must lie near the nominal segment
        // and on the same movement box while that box is the stable winner.
        var p = hit.source().anchor().add(local);
        var b = hit.source();
        double round = 1e-5;
        double span = padding + round;
        return p.x < b.minX() - round || p.x > b.maxX() + round
                || p.y < b.minY() - round || p.y > b.maxY() + round
                || p.z < b.minZ() - round || p.z > b.maxZ() + round
                || !ray.crossesBounds(p.x - span, p.y - span, p.z - span, p.x + span, p.y + span, p.z + span);
    }

    private static boolean stableFailure(Query query, Selection sample, RaycastDecision.Result result,
                                         CollisionBox target, CollisionBox fluid, SimpleCollisionBox exactTarget,
                                         double range, double padding) {
        var ray = sample.ray();
        if (result == RaycastDecision.Result.OCCLUDED && sample.hit() instanceof RaycastHit.Block blocker) {
            // Retain OCCLUDED only while the blocker wins and the declared target is intersected behind it.
            return exactTarget != null && !intersectsEnvelope(new RaySegment(ray.start(), blocker.point()), exactTarget, padding)
                    && Double.isFinite(ray.stableEntryEnd(exactTarget, padding))
                    && query.world.stableBlockHit(ray, blocker, padding, query.context.blockRange(), query.entities);
        }
        if (result == RaycastDecision.Result.OUT_OF_RANGE) {
            if (target == null && fluid == null) return false;
            if (query.target != null) return query.world.distanceTo(query.target, ray.start(), padding) > range;
            return target instanceof SimpleCollisionBox box && distanceTo(box, ray.start(), padding) > range;
        }
        if (result == RaycastDecision.Result.MISS) {
            return sample.rangeRejected() == null && query.world.clearPrefix(sample.fullRay(), padding, query.entities, null, -1);
        }
        if (result != RaycastDecision.Result.WRONG_TARGET || intersectsEnvelope(sample.fullRay(), target, padding)
                || intersectsEnvelope(sample.fullRay(), fluid, padding)) return false;
        if (sample.hit() instanceof RaycastHit.Block other)
            return query.world.stableBlockHit(ray, other, padding, query.context.blockRange(), query.entities);
        if (sample.hit() instanceof RaycastHit.Entity other) {
            for (var entity : query.entities)
                if (entity.id == other.entityId()) return stableEntityHit(query, ray, entity, padding);
        }
        return false;
    }

    private static boolean possibleFromUnreportedOrigin(Query query, RaySegment ray, RaycastHit selected,
                                                        RaycastDecision.Result outcome, CollisionBox target, CollisionBox fluid,
                                                        double allowance) {
        // The origin window is continuous. The padded shapes only bound possible intersections.
        double padding = allowance + TIE_DISTANCE;
        if (!intersectsEnvelope(ray, target, padding) && !intersectsEnvelope(ray, fluid, padding)) return false;
        var blocker = outcome == RaycastDecision.Result.OCCLUDED && selected instanceof RaycastHit.Block block
                ? query.world.owners.get(block.position()) : null;
        return blocker == null || blocker.overhang() || !(blocker.shape() instanceof SimpleCollisionBox box)
                || !blocksAllOrigins(ray, box, target, fluid, padding);
    }

    /** Resolve the nearest selectable target for a ray; interpolation alternatives are not simultaneous boxes. */
    static RaycastHit select(RaySegment ray, RaycastHit block, List<EntityCandidate> entities,
                              RaySegment.Scratch scratch, double allowance) {
        return select(ray, block, entities, scratch, allowance, -1, List.of(), false);
    }

    static RaycastHit select(RaySegment ray, RaycastHit block, List<EntityCandidate> entities,
                                     RaySegment.Scratch scratch, double allowance, int target, List<RaycastHit> intersections,
                                     boolean blockWinsTie) {
        return select(ray, ray, block, entities, scratch, allowance, target, intersections, blockWinsTie, Double.POSITIVE_INFINITY);
    }

    private static RaycastHit select(RaySegment ray, RaySegment clip, RaycastHit block, List<EntityCandidate> entities,
                                     RaySegment.Scratch scratch, double allowance, int target, List<RaycastHit> intersections,
                                     boolean blockWinsTie, double missLimitSquared) {
        if (block instanceof RaycastHit.Ambiguous uncertain) {
            var possible = new ArrayList<>(uncertain.candidates());
            var withoutBlock = select(ray, ray, MISS, entities, scratch, allowance, target, intersections, blockWinsTie, missLimitSquared);
            if (withoutBlock instanceof RaycastHit.Ambiguous entityChoices) possible.addAll(entityChoices.candidates());
            else if (withoutBlock instanceof RaycastHit.Entity) possible.add(withoutBlock);
            return new RaycastHit.Ambiguous(possible, uncertain.incomplete());
        }
        double blockDistance = block instanceof RaycastHit.Block hit ? hit.distance() : Math.sqrt(missLimitSquared);
        double guaranteed = blockDistance;
        double unresolvedDistanceSquared = Double.POSITIVE_INFINITY;
        double positionEnvelopeDistanceSquared = Double.POSITIVE_INFINITY;
        double blockSquared = block instanceof RaycastHit.Block hit ? hit.point().distanceSquared(ray.start()) : missLimitSquared;
        var candidates = new ArrayList<RaycastHit.Entity>();
        for (var entity : entities) {
            double latest = 0;
            int count = 0;
            for (var box : entity.boxes) {
                boolean inside = scratch.containsStart(ray, box.bounds());
                var intercept = inside ? null : scratch.intersect(clip, box.bounds());
                boolean inClip = inside || intercept != null;
                if (!inClip && clip != ray && entity.id == target) intercept = scratch.intersect(ray, box.bounds());
                if (!inside && intercept == null) continue;
                var point = inside ? ray.start() : intercept.point();
                double distanceSquared = point.distanceSquared(ray.start());
                double distance = Math.sqrt(distanceSquared);
                latest = Math.max(latest, distance);
                boolean canLead = inClip && (blockWinsTie ? distanceSquared < blockSquared : distance <= blockDistance + TIE_DISTANCE);
                if (!canLead && entity.id != target) continue;
                var hit = new RaycastHit.Entity(entity.id, point, point.subtract(box.source().anchor()), distance, box.source());
                if (entity.id == target) intersections.add(hit);
                if (!canLead) continue;
                candidates.add(hit);
                count++;
            }
            // This selection is for the sampled origin. The matcher separately proves stability over the window.
            if (count == entity.boxes.size() && entity.exact) guaranteed = Math.min(guaranteed, latest);
            else if (allowance > 0 || !entity.exact) {
                // Only a possible intercept; it cannot eliminate a competing hit.
                double distance = envelopeDistanceSquared(ray, entity.envelope, allowance, scratch);
                unresolvedDistanceSquared = Math.min(unresolvedDistanceSquared, distance);
                if (entity.boxes.isEmpty()) positionEnvelopeDistanceSquared = Math.min(positionEnvelopeDistanceSquared, distance);
            }
        }
        var possible = new LinkedHashSet<RaycastHit>();
        for (var hit : candidates) if (hit.distance() <= guaranteed + TIE_DISTANCE) possible.add(hit);
        if (blockWinsTie ? blockDistance <= guaranteed : blockDistance <= guaranteed + TIE_DISTANCE) possible.add(block);
        double limit = guaranteed + TIE_DISTANCE;
        boolean unresolved = Double.isFinite(unresolvedDistanceSquared) && unresolvedDistanceSquared <= limit * limit;
        if (possible.size() == 1 && !unresolved) return possible.iterator().next();
        if (Double.isFinite(positionEnvelopeDistanceSquared) && positionEnvelopeDistanceSquared <= limit * limit)
            return ambiguous(List.copyOf(possible), RaycastCompleteness.ENTITY_INTERPOLATION_UNVERIFIED);
        return ambiguous(List.copyOf(possible), RaycastCompleteness.AMBIGUOUS_SELECTION);
    }

    private static double envelopeDistanceSquared(RaySegment ray, SimpleCollisionBox box, double allowance,
                                                  RaySegment.Scratch scratch) {
        var expanded = allowance > 0 ? box.copy().expand(allowance) : box;
        return ray.startsInside(expanded) ? 0 : scratch.intersectDistanceSquared(ray, expanded);
    }

    private static RaycastDecision summarize(Query query, List<RaycastDecision.Sample> samples) {
        var hits = new ArrayList<RaycastHit>();
        var incomplete = reasons(query.context);
        var outcomes = EnumSet.noneOf(RaycastDecision.Result.class);
        for (var sample : samples) {
            hits.add(sample.hit());
            outcomes.add(sample.outcome());
            if (sample.hit() instanceof RaycastHit.Ambiguous unknown) incomplete.addAll(unknown.incomplete());
        }
        // MATCH and WRONG_FACE have already been checked over the continuous origin window.
        if (incomplete.size() == 1 && incomplete.contains(RaycastCompleteness.UNREPORTED_POSITION)
                && !samples.isEmpty()
                && (outcomes.contains(RaycastDecision.Result.MATCH)
                || samples.stream().allMatch(RaycastDecision.Sample::originWindowResolved))) {
            incomplete.clear();
        }
        var result = query.context.incomplete().isEmpty() && outcomes.contains(RaycastDecision.Result.MATCH)
                ? RaycastDecision.Result.MATCH : result(incomplete, outcomes);
        var metrics = shadowLog ? new RaycastDecision.Metrics(query.context.candidates().size(), query.cells, query.world.ownerVisits,
                query.world.owners.size(), query.boxTests, query.entities.stream().mapToInt(e -> e.boxes.size()).sum(),
                query.queryNanos, query.queryBytes) : null;
        return new RaycastDecision(result, query.context, hits, incomplete, outcomes, samples, metrics);
    }

    static boolean intersectsEnvelope(RaySegment ray, CollisionBox shape, double allowance) {
        if (shape == null) return false;
        if (shape instanceof SimpleCollisionBox box)
            return ray.crossesBounds(box.minX - allowance, box.minY - allowance, box.minZ - allowance,
                    box.maxX + allowance, box.maxY + allowance, box.maxZ + allowance);
        var parts = new ArrayList<SimpleCollisionBox>(4);
        shape.downCast(parts);
        for (var box : parts) if (intersectsEnvelope(ray, box, allowance)) return true;
        return false;
    }

    /**
     * The target is unreachable from every origin cell in the position window when every monotone
     * cell path from those cells to the target crosses a full block.
     */
    private static boolean sealedCorner(Query query, RaySegment ray, double allowance, Vector3i target) {
        if (target == null) return false;
        var start = ray.start();
        int minX = (int) Math.floor(start.x - allowance), maxX = (int) Math.floor(start.x + allowance);
        int minY = (int) Math.floor(start.y - allowance), maxY = (int) Math.floor(start.y + allowance);
        int minZ = (int) Math.floor(start.z - allowance), maxZ = (int) Math.floor(start.z + allowance);
        if (maxX - minX > 1 || maxY - minY > 1 || maxZ - minZ > 1) return false;
        var targetOwner = query.world.owners.get(target);
        if (targetOwner == null || targetOwner.overhang()) return false;
        for (int x = minX; x <= maxX; x++)
            for (int y = minY; y <= maxY; y++)
                for (int z = minZ; z <= maxZ; z++)
                    if (!sealedFromCell(query, x, y, z, target)) return false;
        return true;
    }

    private static boolean sealedFromCell(Query query, int x, int y, int z, Vector3i target) {
        int dx = Integer.signum(target.x - x), dy = Integer.signum(target.y - y), dz = Integer.signum(target.z - z);
        int spanX = Math.abs(target.x - x), spanY = Math.abs(target.y - y), spanZ = Math.abs(target.z - z);
        if (spanX + spanY + spanZ == 0 || (spanX + 1) * (spanY + 1) * (spanZ + 1) > 64) return false;
        int ny = spanY + 1, nz = spanZ + 1;
        var reachable = new boolean[(spanX + 1) * ny * nz];
        reachable[0] = true;
        for (int i = 0; i <= spanX; i++)
            for (int j = 0; j <= spanY; j++)
                for (int k = 0; k <= spanZ; k++) {
                    int index = (i * ny + j) * nz + k;
                    if (index > 0 && !(i > 0 && reachable[index - ny * nz]
                            || j > 0 && reachable[index - nz] || k > 0 && reachable[index - 1])) continue;
                    if (i == spanX && j == spanY && k == spanZ) return false;
                    if (index > 0) reachable[index] = !query.world.fullCube(new Vector3i(x + i * dx, y + j * dy, z + k * dz));
                }
        return true;
    }

    static boolean blocksAllOrigins(RaySegment ray, SimpleCollisionBox blocker, CollisionBox target,
                                    CollisionBox targetFluid, double allowance) {
        double minX = blocker.minX + allowance, minY = blocker.minY + allowance, minZ = blocker.minZ + allowance;
        double maxX = blocker.maxX - allowance, maxY = blocker.maxY - allowance, maxZ = blocker.maxZ - allowance;
        if (minX >= maxX || minY >= maxY || minZ >= maxZ) return false;
        double entry = ray.entry(minX, minY, minZ, maxX, maxY, maxZ);
        // Include the inside-hit probe and leave a margin at the blocker boundary.
        double bound = entry + .001 + TIE_DISTANCE;
        if (entry <= 0 || bound > 1) return false;
        var beforeBlocker = new RaySegment(ray.start(), ray.pointAt(bound));
        return !intersectsEnvelope(beforeBlocker, target, allowance)
                && !intersectsEnvelope(beforeBlocker, targetFluid, allowance);
    }

    private static RaycastDecision.Result pointResult(Vector3d localPoint, Vector3d declaredPoint, boolean exact) {
        if (declaredPoint == null) return RaycastDecision.Result.MATCH;
        if (localPoint != null && Math.abs(localPoint.x - declaredPoint.x) <= 1e-5
                && Math.abs(localPoint.y - declaredPoint.y) <= 1e-5 && Math.abs(localPoint.z - declaredPoint.z) <= 1e-5) {
            return RaycastDecision.Result.MATCH;
        }
        return exact ? RaycastDecision.Result.WRONG_TARGET : RaycastDecision.Result.POSSIBLE_HIT;
    }

    static RaycastDecision aggregate(RaycastContext context, List<RaycastHit> hits,
                                              Set<RaycastCompleteness> incomplete,
                                              Set<RaycastDecision.Result> outcomes) {
        return new RaycastDecision(result(incomplete, outcomes), context, hits, incomplete, outcomes);
    }

    private static RaycastDecision.Result result(Set<RaycastCompleteness> incomplete, Set<RaycastDecision.Result> outcomes) {
        var result = RaycastDecision.Result.UNKNOWN;
        if (outcomes.contains(RaycastDecision.Result.MATCH)) {
            result = incomplete.isEmpty() ? RaycastDecision.Result.MATCH : RaycastDecision.Result.POSSIBLE_HIT;
        } else if (outcomes.contains(RaycastDecision.Result.POSSIBLE_HIT)) {
            result = RaycastDecision.Result.POSSIBLE_HIT;
        } else if (incomplete.isEmpty() && !outcomes.isEmpty()
                && outcomes.stream().allMatch(RaycastDecision::isDefiniteFailure)) {
            result = outcomes.stream().min(Enum::compareTo).orElseThrow();
        }
        return result;
    }

    static double distanceTo(SimpleCollisionBox box, Vector3d point, double allowance) {
        double x = Math.max(0, Math.max(box.minX - point.x, point.x - box.maxX) - allowance);
        double y = Math.max(0, Math.max(box.minY - point.y, point.y - box.maxY) - allowance);
        double z = Math.max(0, Math.max(box.minZ - point.z, point.z - box.maxZ) - allowance);
        return Math.sqrt(x * x + y * y + z * z);
    }

    private static EnumSet<RaycastCompleteness> reasons(RaycastContext context) {
        EnumSet<RaycastCompleteness> reasons = EnumSet.noneOf(RaycastCompleteness.class);
        reasons.addAll(context.incomplete());
        return reasons;
    }

}
