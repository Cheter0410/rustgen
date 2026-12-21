package com.cheter0410.rustgen;

/**
 * Optional native paths. The default profile "base" runs only the core paths.
 * -Drustgen.profile=full also enables the decoration and structure paths below;
 * they produce the same chunks but showed no measurable speed gain.
 * A flag that is already given on the command line keeps its value.
 */
public final class Profiles {
    private static boolean applied;

    private static final String[] FLAGS = {
        "mode=native", "noise", "directBeard", "routerMath", "aquiferStatus", "surfaceBadlands",
        "surfaceIceberg", "carverSourceSeed", "structureSpread", "endIslandFeature",
        "aquiferSurface", "aquiferPreliminary=native", "aquiferScalarNoise", "routerPreliminary=native",
        "routerBlend", "surfaceClayBands", "oreSelection", "scatteredOre", "countEveryLayer",
        "surfacePlacementFilters", "snowAndFreeze", "snowAndFreezePredicates", "iceSpike", "blueIce",
        "structureReferences", "structureStarts", "structureRings", "structurePieceBounds",
        "structurePieceHeight", "heightRange", "placementGates",
        "aquiferRawFindTop", "oreNeighborReuse", "countPlacement", "noisePlacementCount",
        "offsetPlacement", "inSquarePlacement", "fixedPlacement", "structurePieceCollision",
        "structureGroundHeight", "structureOrientation", "structureTemplatePairs",
        "structureTemplateFilter", "structureTemplateProcess", "structureJigsawOrder",
        "structureJigsawAttach", "structurePoolShuffle", "blockBlobFeature", "blockPile",
        "underwaterMagma", "diskFeature", "springFeature", "replaceBlobs", "singleBlockPillar",
        "steppedColumns",
        "springReuseCallback", "underwaterMagmaSharedCallback", "carverSourceSeedCache",
        "diskReuseCallback", "carverSourceSeedCommit", "oreReuseSegments", "blueIceSharedCallback",
        "snowAndFreezeBatch", "underwaterMagmaJvmOrigin", "springPrefilter", "diskFirstCell",
        "snowFreezeReuseCallback", "blueIceBatchDraws", "blueIceBatchAnchor", "springNeighborTape",
        "blueIceBatchNeighbors", "oreSingleWriteHead", "blueIceBatchAttempt",
        "surfacePreliminaryBatch", "oreOriginReuse", "springTapePreflight",
        "underwaterMagmaBatchFaces", "blockBlobTripleDraw", "snowFreezeDelegatedCombo",
        "paletteSinglePrefixCross", "snowFreezeBatchSupport", "palettePairPrefixCross",
        "surfacePreliminaryPlane",
    };

    private Profiles() { }

    /** Must run before any rustgen class reads its flags; the mixin plugin calls it first. */
    static synchronized void apply() {
        if (applied) return;
        applied = true;
        String profile = System.getProperty("rustgen.profile", "base").toLowerCase(java.util.Locale.ROOT);
        if (!profile.equals("full")) {
            System.setProperty("rustgen.profile", "base");
            return;
        }
        int set = 0;
        for (String flag : FLAGS) {
            int eq = flag.indexOf('=');
            String key = "rustgen." + (eq < 0 ? flag : flag.substring(0, eq));
            String value = eq < 0 ? "true" : flag.substring(eq + 1);
            if (System.getProperty(key) == null) {
                System.setProperty(key, value);
                set++;
            }
        }
        System.setProperty("rustgen.profile", "full");
    }
}
