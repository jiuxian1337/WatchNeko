package cc.watchneko.utils.nmsutil.raycast;

import cc.watchneko.utils.collisions.datatypes.CollisionBox;
import cc.watchneko.utils.collisions.datatypes.ComplexCollisionBox;
import cc.watchneko.utils.collisions.datatypes.HexCollisionBox;
import cc.watchneko.utils.collisions.datatypes.SimpleCollisionBox;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.defaulttags.BlockTags;
import com.github.retrooper.packetevents.protocol.world.states.enums.East;
import com.github.retrooper.packetevents.protocol.world.states.enums.North;
import com.github.retrooper.packetevents.protocol.world.states.enums.Part;
import com.github.retrooper.packetevents.protocol.world.states.enums.South;
import com.github.retrooper.packetevents.protocol.world.states.enums.West;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;

import java.util.Set;

/** Outline and interaction shapes for the modern Java selection profiles. */
final class BlockSelectionShapes {
    private BlockSelectionShapes() {}

    // Unit outlines without an interaction face override.
    private static final Set<StateType> UNIT_OUTLINES = Set.of(StateTypes.STONE, StateTypes.COBBLESTONE,
            StateTypes.DIRT, StateTypes.GRASS_BLOCK, StateTypes.ICE, StateTypes.FROSTED_ICE, StateTypes.POWDER_SNOW,
            StateTypes.BEDROCK, StateTypes.GRAVEL, StateTypes.SAND, StateTypes.RED_SAND, StateTypes.SANDSTONE,
            StateTypes.OBSIDIAN, StateTypes.CRYING_OBSIDIAN, StateTypes.NETHERRACK, StateTypes.END_STONE,
            StateTypes.DEEPSLATE, StateTypes.COBBLED_DEEPSLATE, StateTypes.ANDESITE, StateTypes.GRANITE,
            StateTypes.DIORITE, StateTypes.TUFF, StateTypes.CLAY, StateTypes.BRICKS, StateTypes.STONE_BRICKS,
            StateTypes.MOSSY_COBBLESTONE, StateTypes.SMOOTH_STONE, StateTypes.PACKED_ICE, StateTypes.BLUE_ICE,
            StateTypes.GLOWSTONE, StateTypes.SEA_LANTERN, StateTypes.CRAFTING_TABLE, StateTypes.FURNACE,
            StateTypes.BOOKSHELF, StateTypes.BARREL, StateTypes.COBWEB, StateTypes.TNT, StateTypes.SPONGE,
            StateTypes.SNOW_BLOCK, StateTypes.SLIME_BLOCK, StateTypes.HONEY_BLOCK, StateTypes.SOUL_SAND,
            StateTypes.IRON_BLOCK, StateTypes.GOLD_BLOCK, StateTypes.DIAMOND_BLOCK, StateTypes.EMERALD_BLOCK,
            StateTypes.COAL_BLOCK, StateTypes.REDSTONE_BLOCK, StateTypes.REDSTONE_LAMP, StateTypes.LAPIS_BLOCK,
            StateTypes.NETHERITE_BLOCK, StateTypes.ANCIENT_DEBRIS, StateTypes.RAW_IRON_BLOCK, StateTypes.RAW_GOLD_BLOCK,
            StateTypes.RAW_COPPER_BLOCK, StateTypes.AMETHYST_BLOCK, StateTypes.BUDDING_AMETHYST, StateTypes.CALCITE,
            StateTypes.BASALT, StateTypes.POLISHED_BASALT, StateTypes.SMOOTH_BASALT, StateTypes.BLACKSTONE,
            StateTypes.POLISHED_BLACKSTONE, StateTypes.GILDED_BLACKSTONE, StateTypes.CHISELED_POLISHED_BLACKSTONE,
            StateTypes.POLISHED_DEEPSLATE, StateTypes.CHISELED_DEEPSLATE, StateTypes.POLISHED_TUFF,
            StateTypes.CHISELED_TUFF, StateTypes.CHISELED_TUFF_BRICKS, StateTypes.POLISHED_ANDESITE,
            StateTypes.POLISHED_GRANITE, StateTypes.POLISHED_DIORITE, StateTypes.SMOOTH_SANDSTONE,
            StateTypes.CHISELED_SANDSTONE, StateTypes.CUT_SANDSTONE, StateTypes.RED_SANDSTONE,
            StateTypes.SMOOTH_RED_SANDSTONE, StateTypes.CHISELED_RED_SANDSTONE, StateTypes.CUT_RED_SANDSTONE,
            StateTypes.PRISMARINE, StateTypes.DARK_PRISMARINE, StateTypes.PURPUR_BLOCK, StateTypes.PURPUR_PILLAR,
            StateTypes.QUARTZ_BLOCK, StateTypes.SMOOTH_QUARTZ, StateTypes.CHISELED_QUARTZ_BLOCK, StateTypes.QUARTZ_PILLAR,
            StateTypes.MUD, StateTypes.PACKED_MUD, StateTypes.MUD_BRICKS, StateTypes.SCULK, StateTypes.SCULK_CATALYST,
            StateTypes.SHROOMLIGHT, StateTypes.NETHER_WART_BLOCK, StateTypes.WARPED_WART_BLOCK, StateTypes.HONEYCOMB_BLOCK,
            StateTypes.DRIED_KELP_BLOCK, StateTypes.HAY_BLOCK, StateTypes.BONE_BLOCK, StateTypes.MELON, StateTypes.PUMPKIN,
            StateTypes.CARVED_PUMPKIN, StateTypes.JACK_O_LANTERN, StateTypes.OCHRE_FROGLIGHT, StateTypes.VERDANT_FROGLIGHT,
            StateTypes.PEARLESCENT_FROGLIGHT, StateTypes.RESIN_BLOCK, StateTypes.CHISELED_RESIN_BRICKS,
            StateTypes.CREAKING_HEART, StateTypes.WET_SPONGE, StateTypes.COARSE_DIRT, StateTypes.ROOTED_DIRT,
            StateTypes.PODZOL, StateTypes.MYCELIUM, StateTypes.SOUL_SOIL, StateTypes.MAGMA_BLOCK,
            StateTypes.NOTE_BLOCK, StateTypes.JUKEBOX, StateTypes.DISPENSER, StateTypes.DROPPER, StateTypes.OBSERVER,
            StateTypes.CRAFTER, StateTypes.SMOKER, StateTypes.BLAST_FURNACE, StateTypes.LOOM, StateTypes.CARTOGRAPHY_TABLE,
            StateTypes.FLETCHING_TABLE, StateTypes.SMITHING_TABLE, StateTypes.TARGET, StateTypes.CHISELED_BOOKSHELF,
            StateTypes.RESPAWN_ANCHOR, StateTypes.LODESTONE, StateTypes.TRIAL_SPAWNER, StateTypes.VAULT, StateTypes.SPAWNER);

    private static final Set<StateType> OTHER_OUTLINES = Set.of(StateTypes.KELP, StateTypes.KELP_PLANT,
            StateTypes.TWISTING_VINES, StateTypes.TWISTING_VINES_PLANT, StateTypes.WEEPING_VINES,
            StateTypes.WEEPING_VINES_PLANT, StateTypes.CAVE_VINES, StateTypes.CAVE_VINES_PLANT,
            StateTypes.SEAGRASS, StateTypes.TALL_SEAGRASS, StateTypes.CACTUS, StateTypes.SUGAR_CANE,
            StateTypes.LANTERN, StateTypes.SOUL_LANTERN, StateTypes.FARMLAND, StateTypes.DIRT_PATH,
            StateTypes.ENCHANTING_TABLE, StateTypes.IRON_BARS, StateTypes.CHAIN, StateTypes.IRON_CHAIN,
            StateTypes.END_ROD, StateTypes.BELL, StateTypes.GRINDSTONE, StateTypes.STONECUTTER,
            StateTypes.LEVER, StateTypes.REPEATER, StateTypes.COMPARATOR, StateTypes.TRIPWIRE_HOOK,
            StateTypes.POINTED_DRIPSTONE, StateTypes.TORCH, StateTypes.WALL_TORCH, StateTypes.SOUL_TORCH,
            StateTypes.SOUL_WALL_TORCH, StateTypes.REDSTONE_TORCH, StateTypes.REDSTONE_WALL_TORCH,
            StateTypes.COPPER_TORCH, StateTypes.COPPER_WALL_TORCH, StateTypes.AMETHYST_CLUSTER,
            StateTypes.SMALL_AMETHYST_BUD, StateTypes.MEDIUM_AMETHYST_BUD, StateTypes.LARGE_AMETHYST_BUD,
            StateTypes.SCULK_SENSOR, StateTypes.CALIBRATED_SCULK_SENSOR, StateTypes.SCULK_SHRIEKER,
            StateTypes.DAYLIGHT_DETECTOR, StateTypes.AZALEA, StateTypes.FLOWERING_AZALEA, StateTypes.MUD,
            StateTypes.SOUL_SAND, StateTypes.NETHER_PORTAL, StateTypes.DRAGON_EGG, StateTypes.TURTLE_EGG,
            StateTypes.SNIFFER_EGG, StateTypes.BREWING_STAND, StateTypes.FLOWER_POT);

    private static final CollisionBox LECTERN_NORTH = lectern(BlockFace.NORTH);
    private static final CollisionBox LECTERN_SOUTH = lectern(BlockFace.SOUTH);
    private static final CollisionBox LECTERN_WEST = lectern(BlockFace.WEST);
    private static final CollisionBox LECTERN_EAST = lectern(BlockFace.EAST);

    private static boolean unitOutline(StateType type) {
        String name = type.getName();
        return UNIT_OUTLINES.contains(type) || BlockTags.PLANKS.contains(type) || BlockTags.LOGS.contains(type)
                || BlockTags.LEAVES.contains(type) || BlockTags.WOOL.contains(type) || BlockTags.GLASS_BLOCKS.contains(type)
                || name.endsWith("_ore") || name.endsWith("_concrete")
                || name.endsWith("_concrete_powder") || name.endsWith("_terracotta")
                || name.endsWith("_bricks") || name.endsWith("_tiles")
                || name.endsWith("_copper") || name.endsWith("_copper_bulb");
    }

    static boolean verifiedOwner(StateType type) {
        return type.isAir() || type == StateTypes.WATER || type == StateTypes.LAVA || unitOutline(type)
                || type == StateTypes.SCAFFOLDING || type == StateTypes.COMPOSTER || BlockTags.SLABS.contains(type)
                || BlockTags.STAIRS.contains(type) || BlockTags.FENCES.contains(type) || BlockTags.WALLS.contains(type)
                || BlockTags.DOORS.contains(type) || BlockTags.TRAPDOORS.contains(type) || BlockTags.WOOL_CARPETS.contains(type)
                || type.getName().endsWith("_pane") || type == StateTypes.CHEST || type == StateTypes.TRAPPED_CHEST
                || type == StateTypes.ENDER_CHEST || type == StateTypes.SNOW || type == StateTypes.LADDER
                || type == StateTypes.CAULDRON || type == StateTypes.HOPPER || type == StateTypes.PALE_MOSS_CARPET
                || BlockTags.BEDS.contains(type) || type == StateTypes.REDSTONE_WIRE || type == StateTypes.VINE
                || type == StateTypes.LECTERN || type == StateTypes.CHORUS_PLANT
                || OTHER_OUTLINES.contains(type) || BlockTags.LANTERNS.contains(type)
                || BlockTags.BARS.contains(type) || BlockTags.CHAINS.contains(type)
                || BlockTags.CANDLES.contains(type) || BlockTags.RAILS.contains(type)
                || BlockTags.BUTTONS.contains(type) || BlockTags.ANVIL.contains(type)
                || BlockTags.LIGHTNING_RODS.contains(type) || BlockTags.WOODEN_SHELVES.contains(type)
                || BlockTags.COPPER_CHESTS.contains(type) || BlockTags.COPPER_GOLEM_STATUES.contains(type)
                || BlockTags.FLOWER_POTS.contains(type)
                || BlockTags.STANDING_SIGNS.contains(type) || BlockTags.WALL_SIGNS.contains(type)
                || BlockTags.WALL_HANGING_SIGNS.contains(type) || type.getName().endsWith("_banner");
    }

    static CollisionBox outline(WrappedBlockState block, StateType heldItem, int x, int y, int z) {
        if (unitOutline(block.getType())) return new SimpleCollisionBox(x, y, z);
        if (block.getType() == StateTypes.REDSTONE_WIRE) return redstoneWire(block).offset(x, y, z);
        if (block.getType() == StateTypes.VINE) return vine(block).offset(x, y, z);
        if (block.getType() == StateTypes.LECTERN) return lecternLocal(block).offset(x, y, z);
        if (block.getType() == StateTypes.CHORUS_PLANT) return chorusPlant(block).offset(x, y, z);
        if (block.getType() == StateTypes.PALE_MOSS_CARPET) {
            var shape = new ComplexCollisionBox(5);
            if (block.isBottom()) shape.add(box(0, 0, 0, 16, 1, 16));
            if (block.getNorth() != North.NONE) shape.add(box(0, 0, 0, 16, block.getNorth() == North.LOW ? 10 : 16, 1));
            if (block.getSouth() != South.NONE) shape.add(box(0, 0, 15, 16, block.getSouth() == South.LOW ? 10 : 16, 16));
            if (block.getWest() != West.NONE) shape.add(box(0, 0, 0, 1, block.getWest() == West.LOW ? 10 : 16, 16));
            if (block.getEast() != East.NONE) shape.add(box(15, 0, 0, 16, block.getEast() == East.LOW ? 10 : 16, 16));
            return shape.isNull() ? new SimpleCollisionBox(x, y, z) : shape.offset(x, y, z);
        }
        if (BlockTags.BEDS.contains(block.getType())) {
            var end = block.getPart() == Part.FOOT ? block.getFacing().getOppositeFace() : block.getFacing();
            var bed = new ComplexCollisionBox(3, box(0, 3, 0, 16, 9, 16));
            for (int side = 0; side <= 13; side += 13) {
                int legX = end.getModX() == 0 ? side : end.getModX() > 0 ? 13 : 0;
                int legZ = end.getModZ() == 0 ? side : end.getModZ() > 0 ? 13 : 0;
                bed.add(box(legX, 0, legZ, legX + 3, 3, legZ + 3));
            }
            return bed.offset(x, y, z);
        }
        if (block.getType() == StateTypes.COMPOSTER) {
            int floor = Math.max(2, 1 + 2 * Math.min(7, block.getLevel()));
            return new ComplexCollisionBox(5, box(0, 0, 0, 16, floor, 16),
                    box(0, floor, 0, 2, 16, 16), box(14, floor, 0, 16, 16, 16),
                    box(2, floor, 0, 14, 16, 2), box(2, floor, 14, 14, 16, 16)).offset(x, y, z);
        }
        if (block.getType() != StateTypes.SCAFFOLDING) return null;
        if (heldItem == StateTypes.SCAFFOLDING) return new SimpleCollisionBox(x, y, z);

        var shape = new ComplexCollisionBox(6, box(0, 14, 0, 16, 16, 16),
                box(0, 0, 0, 2, 16, 2), box(14, 0, 0, 16, 16, 2),
                box(0, 0, 14, 2, 16, 16), box(14, 0, 14, 16, 16, 16));
        if (block.isBottom()) shape.add(box(0, 0, 0, 16, 2, 16));
        return shape.offset(x, y, z);
    }

    private static CollisionBox redstoneWire(WrappedBlockState block) {
        var north = block.getNorth();
        var east = block.getEast();
        var south = block.getSouth();
        var west = block.getWest();
        int right = east == East.NONE ? 13 : 16;
        var wire = new ComplexCollisionBox(7);
        // The first box in native clip order breaks a tie at a shared edge.
        if (west != West.NONE) {
            wire.add(box(0, 0, 3, right, 1, 13));
            if (north != North.NONE) wire.add(box(3, 0, 0, 13, 1, 3));
            if (south != South.NONE) wire.add(box(3, 0, 13, 13, 1, 16));
        } else if (north == North.NONE && south == South.NONE) {
            wire.add(box(3, 0, 3, right, 1, 13));
        } else {
            wire.add(box(3, 0, north == North.NONE ? 3 : 0, 13, 1, south == South.NONE ? 13 : 16));
            if (east != East.NONE) wire.add(box(13, 0, 3, 16, 1, 13));
        }
        if (west == West.UP) wire.add(box(0, 1, 3, 1, 16, 13));
        if (north == North.UP) wire.add(box(3, 1, 0, 13, 16, 1));
        if (south == South.UP) wire.add(box(3, 1, 15, 13, 16, 16));
        if (east == East.UP) wire.add(box(15, 1, 3, 16, 16, 13));
        return wire;
    }

    private static CollisionBox vine(WrappedBlockState block) {
        int west = block.getWest() == West.TRUE ? 1 : 0;
        int north = block.getNorth() == North.TRUE ? 1 : 0;
        int east = block.getEast() == East.TRUE ? 15 : 16;
        int south = block.getSouth() == South.TRUE ? 15 : 16;
        var shape = new ComplexCollisionBox(5);
        if (west == 1) shape.add(box(0, 0, 0, 1, 16, 16));
        if (north == 1) shape.add(box(west, 0, 0, 16, 16, 1));
        if (south == 15) shape.add(box(west, 0, 15, 16, 16, 16));
        if (east == 15) shape.add(box(15, 0, north, 16, 16, south));
        if (block.isUp()) shape.add(box(west, 15, north, east, 16, south));
        return shape.isNull() ? box(0, 0, 0, 16, 16, 16) : shape;
    }

    private static CollisionBox chorusPlant(WrappedBlockState block) {
        boolean west = block.getWest() == West.TRUE;
        boolean east = block.getEast() == East.TRUE;
        boolean north = block.getNorth() == North.TRUE;
        boolean south = block.getSouth() == South.TRUE;
        var shape = new ComplexCollisionBox(6);
        int top = block.isUp() ? 16 : 13;
        if (block.isDown()) {
            shape.add(box(3, 0, 3, 13, top, 13));
            if (west) shape.add(box(0, 3, 3, 3, 13, 13));
            if (north) shape.add(box(3, 3, 0, 13, 13, 3));
            if (south) shape.add(box(3, 3, 13, 13, 13, 16));
            if (east) shape.add(box(13, 3, 3, 16, 13, 13));
        } else if (!west && !east && !north && !south) {
            return box(3, 3, 3, 13, top, 13);
        } else {
            if (west || !north && !south) {
                shape.add(box(west ? 0 : 3, 3, 3, east ? 16 : 13, 13, 13));
                if (north) shape.add(box(3, 3, 0, 13, 13, 3));
                if (south) shape.add(box(3, 3, 13, 13, 13, 16));
            } else {
                shape.add(box(3, 3, north ? 0 : 3, 13, 13, south ? 16 : 13));
                if (east) shape.add(box(13, 3, 3, 16, 13, 13));
            }
            if (block.isUp()) shape.add(box(3, 13, 3, 13, 16, 13));
        }
        return shape;
    }

    static CollisionBox lecternLocal(WrappedBlockState block) {
        return switch (block.getFacing()) {
            case SOUTH -> LECTERN_SOUTH.copy();
            case WEST -> LECTERN_WEST.copy();
            case EAST -> LECTERN_EAST.copy();
            default -> LECTERN_NORTH.copy();
        };
    }

    private static CollisionBox lectern(BlockFace face) {
        var shape = new ComplexCollisionBox(11, box(0, 0, 0, 16, 2, 16), box(4, 2, 4, 12, 14, 12));
        double low = .3333333125;
        double high = .6041666875;
        // The three steps overlap the post. Keep the native box order at their joins.
        if (face == BlockFace.WEST) {
            shape.add(new SimpleCollisionBox(.0625, .625, 0, .25, .875, 1));
            shape.add(new SimpleCollisionBox(.25, .625, 0, low, .875, .25));
            shape.add(new SimpleCollisionBox(.25, .625, .75, low, .875, 1));
            shape.add(new SimpleCollisionBox(low, .75, 0, high, 1, .25));
            shape.add(new SimpleCollisionBox(low, .75, .75, high, 1, 1));
            shape.add(new SimpleCollisionBox(low, .875, .25, .875, 1, .75));
            shape.add(new SimpleCollisionBox(high, .875, 0, .875, 1.125, .25));
            shape.add(new SimpleCollisionBox(high, .875, .75, .875, 1.125, 1));
            shape.add(new SimpleCollisionBox(high, 1, .25, .875, 1.125, .75));
        } else if (face == BlockFace.EAST) {
            shape.add(new SimpleCollisionBox(1 - low, .625, 0, .9375, .875, .25));
            shape.add(new SimpleCollisionBox(1 - low, .625, .75, .9375, .875, 1));
            shape.add(new SimpleCollisionBox(.75, .625, .25, .9375, .875, .75));
            shape.add(new SimpleCollisionBox(1 - high, .75, 0, 1 - low, 1, .25));
            shape.add(new SimpleCollisionBox(1 - high, .75, .75, 1 - low, 1, 1));
            shape.add(new SimpleCollisionBox(.125, .875, 0, 1 - high, 1.125, 1));
            shape.add(new SimpleCollisionBox(1 - high, .875, .25, 1 - low, 1, .75));
        } else {
            boolean reverse = face == BlockFace.SOUTH;
            lecternStep(shape, reverse, 0, .625, .0625, .25, .875, low);
            lecternStep(shape, reverse, .25, .625, .0625, 1, .875, .25);
            lecternStep(shape, reverse, .75, .625, .25, 1, .875, low);
            lecternStep(shape, reverse, 0, .75, low, .25, 1, high);
            lecternStep(shape, reverse, .75, .75, low, 1, 1, high);
            lecternStep(shape, reverse, 0, .875, high, 1, 1.125, .875);
            lecternStep(shape, reverse, .25, .875, low, .75, 1, high);
        }
        return shape;
    }

    private static void lecternStep(ComplexCollisionBox shape, boolean reverse, double x, double y, double z,
                                    double maxX, double maxY, double maxZ) {
        shape.add(new SimpleCollisionBox(x, y, reverse ? 1 - maxZ : z, maxX, maxY, reverse ? 1 - z : maxZ));
    }

    static CollisionBox faceOverride(WrappedBlockState block, int x, int y, int z) {
        StateType type = block.getType();
        if (type == StateTypes.SCAFFOLDING || type == StateTypes.COMPOSTER) return new SimpleCollisionBox(x, y, z);
        if (BlockTags.CAULDRONS.contains(type)) return box(2, 4, 2, 14, 16, 14).offset(x, y, z);
        if (type != StateTypes.HOPPER) return null;

        var funnel = box(2, 11, 2, 14, 16, 14);
        var outlet = switch (block.getFacing()) {
            case EAST -> box(12, 8, 6, 16, 10, 10);
            case WEST -> box(0, 8, 6, 4, 10, 10);
            case NORTH -> box(6, 8, 0, 10, 10, 4);
            case SOUTH -> box(6, 8, 12, 10, 10, 16);
            default -> null;
        };
        return (outlet == null ? funnel : new ComplexCollisionBox(2, funnel, outlet)).offset(x, y, z);
    }

    private static SimpleCollisionBox box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return new HexCollisionBox(minX, minY, minZ, maxX, maxY, maxZ);
    }
}
