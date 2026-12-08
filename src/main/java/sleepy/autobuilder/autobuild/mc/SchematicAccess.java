package sleepy.autobuilder.autobuild.mc;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import sleepy.autobuilder.autobuild.core.Box3i;

import java.util.Map;

/**
 * Narrow interface around Litematica. The implementation class is only loaded when Litematica is
 * present, so the rest of the addon never links against Litematica classes.
 */
public interface SchematicAccess {
    PlacementSnapshot snapshot();

    boolean isWorldReady();

    BlockState expectedState(BlockPos pos);

    record PlacementSnapshot(
            String placementName,
            String schematicName,
            BlockPos origin,
            Box3i boundingBox,
            Map<String, Box3i> subRegions,
            String selectedSubRegion,
            String rotation,
            String mirror,
            String filePath,
            long fileSize,
            long fileModified,
            String fileHash,
            int declaredBlocks,
            int declaredVolume,
            int subRegionCount
    ) {
        public PlacementSnapshot {
            placementName = placementName == null ? "" : placementName;
            schematicName = schematicName == null ? "" : schematicName;
            origin = origin == null ? BlockPos.ORIGIN : origin.toImmutable();
            subRegions = subRegions == null ? Map.of() : Map.copyOf(subRegions);
            selectedSubRegion = selectedSubRegion == null ? "" : selectedSubRegion;
            rotation = rotation == null ? "" : rotation;
            mirror = mirror == null ? "" : mirror;
            filePath = filePath == null ? "" : filePath;
            fileHash = fileHash == null ? "" : fileHash;
            declaredBlocks = Math.max(0, declaredBlocks);
            declaredVolume = Math.max(0, declaredVolume);
            subRegionCount = Math.max(0, subRegionCount);
        }

        /**
         * True when two snapshots describe the same schematic, placement transform, and selected
         * region. A non-empty content hash must match; if the hash is unavailable for an in-memory
         * schematic, the file metadata and schematic metadata are compared instead.
         */
        public boolean sameIdentity(PlacementSnapshot other) {
            if (other == null) return false;
            if (!schematicName.equals(other.schematicName)) return false;
            if (!origin.equals(other.origin)) return false;
            if (!boundingBox.equals(other.boundingBox)) return false;
            if (!subRegions.equals(other.subRegions)) return false;
            if (!selectedSubRegion.equals(other.selectedSubRegion)) return false;
            if (!rotation.equals(other.rotation)) return false;
            if (!mirror.equals(other.mirror)) return false;
            if (!fileHash.isEmpty() && !other.fileHash.isEmpty() && !fileHash.equals(other.fileHash)) {
                return false;
            }
            if (fileSize != other.fileSize || fileModified != other.fileModified) return false;
            return declaredBlocks == other.declaredBlocks && declaredVolume == other.declaredVolume
                    && subRegionCount == other.subRegionCount;
        }
    }
}
