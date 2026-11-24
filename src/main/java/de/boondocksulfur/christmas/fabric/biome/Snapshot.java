package de.boondocksulfur.christmas.fabric.biome;

/**
 * Decoded snapshot of one chunk: the original biome key of every 4x4 column cell on each
 * stored layer, plus the columns that already carried a snow layer or ice before the
 * conversion.
 *
 * @param cells    {@code [layer][cell]} with {@code cell = (x >> 2) * 4 + (z >> 2)}
 * @param yStart   Y of the first layer
 * @param yStep    Y distance between layers
 * @param snowMask 32-byte column mask, bit set = snow layer on the surface before the event
 * @param iceMask  32-byte column mask, bit set = ice on the surface before the event
 */
public record Snapshot(String[][] cells, int yStart, int yStep, byte[] snowMask, byte[] iceMask) {

    /** Bytes of one 16x16 column mask. */
    public static final int MASK_BYTES = 32;

    public int layers() {
        return cells.length;
    }

    /** Exclusive upper Y bound covered by this snapshot. */
    public int yEnd() {
        return yStart + cells.length * yStep;
    }

    public Layout layout() {
        return new Layout(yStart, yStep, cells.length);
    }

    /** Biome key stored for the layer containing {@code y}, or {@code null} outside the range. */
    public String biomeAt(int x, int z, int y) {
        int layer = (y - yStart) / yStep;
        if (y < yStart || layer >= cells.length) return null;
        return cells[layer][cell(x, z)];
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
     * @param yStart Y of the first layer
     * @param yStep  Y distance between layers
     * @param layers number of layers
     */
    public record Layout(int yStart, int yStep, int layers) {

        /** Y of the highest stored layer. */
        public int topLayerY() {
            return yStart + (layers - 1) * yStep;
        }
    }
}
