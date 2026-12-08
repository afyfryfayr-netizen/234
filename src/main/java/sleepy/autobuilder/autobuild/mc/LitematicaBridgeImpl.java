package sleepy.autobuilder.autobuild.mc;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.SchematicMetadata;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import sleepy.autobuilder.autobuild.core.Box3i;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Direct Litematica 0.19.61 / Minecraft 1.21.1 adapter. Loaded reflectively by
 * {@link LitematicaBridge}; never referenced when Litematica is absent.
 */
public final class LitematicaBridgeImpl implements SchematicAccess {
    private static String hashPath = "";
    private static long hashSize = -1L;
    private static long hashModified = -1L;
    private static String hashValue = "";

    @Override
    public PlacementSnapshot snapshot() {
        SchematicPlacement placement = DataManager.getSchematicPlacementManager().getSelectedSchematicPlacement();
        if (placement == null) return null;

        Map<String, Box3i> regions = new LinkedHashMap<>();
        try {
            placement.getSubRegionBoxes(SubRegionPlacement.RequiredEnabled.ANY).forEach((name, box) -> {
                Box3i converted = convert(box);
                if (converted != null) regions.put(name, converted);
            });
        } catch (Throwable ignored) {
            // Older or malformed placements can lack sub-region boxes; the enclosing box is enough.
        }

        Box3i bounds = convert(placement.getEclosingBox());
        if (bounds == null) {
            bounds = union(regions);
        }
        if (bounds == null) return null;

        LitematicaSchematic schematic = placement.getSchematic();
        String schematicName = "";
        if (schematic != null && schematic.getFile() != null) {
            schematicName = schematic.getFile().getName();
        }
        if (schematicName.isEmpty()) schematicName = placement.getName();
        String selected = placement.getSelectedSubRegionName();
        if (selected == null) selected = "";

        File file = schematic != null ? schematic.getFile() : null;
        if (file == null) file = placement.getSchematicFile();
        String filePath = file == null ? "" : file.getAbsolutePath();
        long fileSize = file == null ? 0L : file.length();
        long fileModified = file == null ? 0L : file.lastModified();
        String fileHash = hash(file);

        int declaredBlocks = 0;
        int declaredVolume = 0;
        int subRegionCount = 0;
        try {
            if (schematic != null) {
                subRegionCount = schematic.getSubRegionCount();
                SchematicMetadata metadata = schematic.getMetadata();
                if (metadata != null) {
                    declaredBlocks = metadata.getTotalBlocks();
                    declaredVolume = metadata.getTotalVolume();
                }
            }
        } catch (Throwable ignored) {
            // Metadata is diagnostic only; the actual schematic world read decides completeness.
        }

        return new PlacementSnapshot(
                placement.getName(),
                schematicName,
                placement.getOrigin(),
                bounds,
                regions,
                selected,
                placement.getRotation().name(),
                placement.getMirror().name(),
                filePath,
                fileSize,
                fileModified,
                fileHash,
                declaredBlocks,
                declaredVolume,
                subRegionCount
        );
    }

    @Override
    public boolean isWorldReady() {
        return SchematicWorldHandler.getSchematicWorld() != null;
    }

    @Override
    public BlockState expectedState(BlockPos pos) {
        WorldSchematic world = SchematicWorldHandler.getSchematicWorld();
        if (world == null || pos == null) return null;
        // World.getBlockState() returns air for a chunk that has not been loaded yet. That is not
        // the same thing as a schematic air block, so check the schematic chunk first and report
        // unavailable instead of silently turning missing data into air.
        if (world.getChunkManager().getChunkIfExists(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return null;
        }
        return world.getBlockState(pos);
    }

    private static Box3i convert(Box box) {
        if (box == null || box.getPos1() == null || box.getPos2() == null) return null;
        BlockPos a = box.getPos1();
        BlockPos b = box.getPos2();
        return Box3i.of(a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ());
    }

    private static Box3i union(Map<String, Box3i> regions) {
        if (regions.isEmpty()) return null;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (Box3i box : regions.values()) {
            minX = Math.min(minX, box.minX());
            minY = Math.min(minY, box.minY());
            minZ = Math.min(minZ, box.minZ());
            maxX = Math.max(maxX, box.maxX());
            maxY = Math.max(maxY, box.maxY());
            maxZ = Math.max(maxZ, box.maxZ());
        }
        return new Box3i(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * SHA-256 of the schematic file. The result is cached by path, size and modification time, so
     * the scan identity check can call {@link #snapshot()} frequently without re-reading the file.
     */
    private static String hash(File file) {
        if (file == null || !file.isFile()) return "";
        String path = file.getAbsolutePath();
        long size = file.length();
        long modified = file.lastModified();
        if (path.equals(hashPath) && size == hashSize && modified == hashModified) {
            return hashValue;
        }
        String computed = "";
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            computed = HexFormat.of().formatHex(digest.digest());
        } catch (Exception ignored) {
            computed = "";
        }
        hashPath = path;
        hashSize = size;
        hashModified = modified;
        hashValue = computed;
        return computed;
    }
}
