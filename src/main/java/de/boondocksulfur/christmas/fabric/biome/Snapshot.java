package de.boondocksulfur.christmas.fabric.biome;

/**
 * Decoded snapshot of one chunk: the original biomes, plus the columns that already carried a
 * snow layer or ice before the conversion.
 *
 * <p>Two resolutions exist. Block snapshots (Minecraft 26.4 and later, which stores a biome per
 * block) hold one layer per Y with a biome for every column. Cell snapshots were taken while
 * Minecraft stored biomes in 4x4x4 cells; they hold layers {@code yStep} apart with one biome
 * per 4x4 column cell and are still read, so a restore after the update works.
 *
 * @param palette  distinct biome keys
 * @param biomes   palette indices: {@code layer * 256 + (x << 4 | z)} for block snapshots,
 *                 {@code layer * 16 + cell(x, z)} for cell snapshots
 * @param layout   Y layout and resolution
 * @param snowMask 32-byte column mask, bit set = snow layer on the surface before the event
 * @param iceMask  32-byte column mask, bit set = ice on the surface before the event
 */
public record Snapshot(String[] palette, short[] biomes, Layout layout, byte[] snowMask, byte[] iceMask) {

    /** Bytes of one 16x16 column mask. */
    public static final int MASK_BYTES = 32;
    /** Biome cell size of cell snapshots. */
    public static final int CELL = 4;
    public static final int COLUMNS = 256;
    public static final int CELLS = 16;

    public Snapshot {
        if (biomes.length != layout.layers() * layout.entriesPerLayer()) {
            throw new IllegalArgumentException("biome count does not match the layout");
        }
    }

    public int layers() {
        return layout.layers();
    }

    public int yStart() {
        return layout.yStart();
    }

    public int yStep() {
        return layout.yStep();
    }

    /** Exclusive upper Y bound of the stored layers. */
    public int yEnd() {
        return layout.yStart() + layout.layers() * layout.yStep();
    }

    /**
     * Stored biome of the layer containing {@code y} (cell snapshots: the layer below it), for
     * decisions about a column; {@code null} outside the stored range.
     */
    public String biomeAt(int x, int z, int y) {
        int layer = Math.floorDiv(y - layout.yStart(), layout.yStep());
        if (layer < 0 || layer >= layout.layers()) return null;
        return entry(layer, x, z);
    }

    /**
     * Biome a restore writes into block {@code x, y, z} (chunk-local x/z), or {@code null} if
     * the snapshot does not cover that block. Cell snapshots cover the whole cell of each layer,
     * like the restore did while biomes were stored in cells.
     */
    public String originalAt(int x, int y, int z) {
        int layer = layout.layerFor(y);
        return layer < 0 ? null : entry(layer, x, z);
    }

    private String entry(int layer, int x, int z) {
        int index = layout.blockPrecise()
                ? layer * COLUMNS + (((x & 15) << 4) | (z & 15))
                : layer * CELLS + cell(x, z);
        return palette[biomes[index] & 0xFFFF];
    }

    public boolean hadSnow(int x, int z) {
        return isBitSet(snowMask, x, z);
    }

    public boolean hadIce(int x, int z) {
        return isBitSet(iceMask, x, z);
    }

    /** Index of the 4x4 column cell containing block column {@code x, z} (chunk-local). */
    public static int cell(int x, int z) {
        return ((x & 15) >> 2) * 4 + ((z & 15) >> 2);
    }

    public static boolean isBitSet(byte[] mask, int x, int z) {
        if (mask == null) return false;
        int i = ((x & 15) << 4) | (z & 15);
        return (mask[i >> 3] & (1 << (i & 7))) != 0;
    }

    public static void setBit(byte[] mask, int x, int z) {
        int i = ((x & 15) << 4) | (z & 15);
        mask[i >> 3] |= (byte) (1 << (i & 7));
    }

    public static void clearBit(byte[] mask, int x, int z) {
        int i = ((x & 15) << 4) | (z & 15);
        mask[i >> 3] &= (byte) ~(1 << (i & 7));
    }

    /**
     * Y layout of a snapshot.
     *
     * @param yStart       Y of the first layer
     * @param yStep        Y distance between layers (1 for block snapshots)
     * @param layers       number of layers
     * @param blockPrecise {@code true} for block snapshots, {@code false} for cell snapshots
     */
    public record Layout(int yStart, int yStep, int layers, boolean blockPrecise) {

        /** Layout of a block snapshot covering {@code fromY} up to and including {@code toY}. */
        public static Layout blocks(int fromY, int toY) {
            return new Layout(fromY, 1, Math.max(1, toY - fromY + 1), true);
        }

        /** Y of the highest stored layer. */
        public int topLayerY() {
            return yStart + (layers - 1) * yStep;
        }

        int entriesPerLayer() {
            return blockPrecise ? COLUMNS : CELLS;
        }

        /** Lowest Y {@link #layerFor} covers. */
        public int minCoveredY() {
            return blockPrecise ? yStart : Math.floorDiv(yStart, CELL) * CELL;
        }

        /** Exclusive upper Y bound {@link #layerFor} covers. */
        public int maxCoveredY() {
            return blockPrecise ? yStart + layers : Math.floorDiv(topLayerY(), CELL) * CELL + CELL;
        }

        public boolean covers(int y) {
            return layerFor(y) >= 0;
        }

        /**
         * Layer whose biome belongs to block height {@code y}, or -1. Cell snapshots: the first
         * layer inside the 4-block cell containing {@code y}.
         */
        public int layerFor(int y) {
            if (blockPrecise) {
                int layer = y - yStart;
                return layer >= 0 && layer < layers ? layer : -1;
            }
            int cellStart = Math.floorDiv(y, CELL) * CELL;
            int layer = Math.max(0, Math.ceilDiv(cellStart - yStart, yStep));
            return layer < layers && yStart + layer * yStep < cellStart + CELL ? layer : -1;
        }
    }
}
