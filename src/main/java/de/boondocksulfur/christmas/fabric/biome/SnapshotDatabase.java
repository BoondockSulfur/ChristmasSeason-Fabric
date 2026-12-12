package de.boondocksulfur.christmas.fabric.biome;

import de.boondocksulfur.christmas.fabric.util.LanguageManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * SQLite store for the original biomes of every chunk touched by the event.
 *
 * <p>All public methods are synchronised: snapshots are written on the server thread while
 * status queries and the startup check may read from worker threads.
 *
 * <p>Snapshot payload (GZIP), header {@code [format:1] [layers:2] [yStart:2] [yStep:1]
 * [snowMask:32] [iceMask:32]}, then:
 * <ul>
 *   <li>{@code 0x42} block snapshot (written since Minecraft 26.4): {@code [paletteSize:2]},
 *       the palette as {@code [len:1][utf8 namespaced biome key]} entries, then per layer 256
 *       palette indices (x-major), one byte each, or two bytes if the palette has more than
 *       256 entries.</li>
 *   <li>{@code 0x41} cell snapshot (Minecraft up to 26.3, same format as the Paper plugin;
 *       read only): per layer 16 cells (x-major, 4x4 columns each) as
 *       {@code [len:1][utf8 namespaced biome key]}.</li>
 * </ul>
 */
public final class SnapshotDatabase {

    private static final int FORMAT_CELLS_MASKS = 0x41;
    private static final int FORMAT_BLOCKS_MASKS = 0x42;
    /** Longest biome key accepted; anything longer means the stream is misaligned. */
    private static final int MAX_KEY_LENGTH = 200;

    private final Path file;
    private final LanguageManager lang;
    private final boolean readOnly;
    private Connection connection;
    /** Stored chunks, kept in memory so chunk loads never query the database. */
    private Set<ChunkKey> chunkIndex;

    private record ChunkKey(String world, int x, int z) {
    }

    public SnapshotDatabase(Path file, LanguageManager lang) {
        this(file, lang, false);
    }

    /** @param readOnly {@code true} for backups: no journal mode change, no schema, no writes */
    public SnapshotDatabase(Path file, LanguageManager lang, boolean readOnly) {
        this.file = file;
        this.lang = lang;
        this.readOnly = readOnly;
    }

    public Path file() {
        return file;
    }

    /** Opens the connection and creates the schema if needed. */
    public synchronized void open() throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            lang.logError("log.database.jdbc-not-found");
            throw new SQLException("SQLite driver not found", e);
        }
        connection = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());

        try (Statement stmt = connection.createStatement()) {
            if (readOnly) {
                stmt.execute("PRAGMA query_only = ON");
                return;
            }
            stmt.execute("PRAGMA journal_mode = WAL");
            stmt.execute("PRAGMA synchronous = NORMAL");
            stmt.execute("PRAGMA cache_size = 10000");
            stmt.execute("PRAGMA temp_store = MEMORY");
            stmt.execute("CREATE TABLE IF NOT EXISTS chunks (world TEXT NOT NULL, x INTEGER NOT NULL, z INTEGER NOT NULL, "
                    + "biomes BLOB NOT NULL, timestamp INTEGER NOT NULL, PRIMARY KEY (world, x, z))");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_timestamp ON chunks(timestamp)");
            // Columns where players placed snow layers / ice while the event was active
            stmt.execute("CREATE TABLE IF NOT EXISTS placed_columns (world TEXT NOT NULL, x INTEGER NOT NULL, "
                    + "z INTEGER NOT NULL, PRIMARY KEY (world, x, z))");
            // Surface snow/ice of unconverted neighbour chunks, taken before the event's snow
            // could spill over the chunk border (x/z are chunk coordinates)
            stmt.execute("CREATE TABLE IF NOT EXISTS border_masks (world TEXT NOT NULL, x INTEGER NOT NULL, "
                    + "z INTEGER NOT NULL, snow BLOB NOT NULL, ice BLOB NOT NULL, PRIMARY KEY (world, x, z))");
            // Snow layers and ice formed by the weather during the event, packed positions
            // (see FormedBlocks; x/z are chunk coordinates)
            stmt.execute("CREATE TABLE IF NOT EXISTS formed_blocks (world TEXT NOT NULL, x INTEGER NOT NULL, "
                    + "z INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY (world, x, z))");
        }
        Set<ChunkKey> index = ConcurrentHashMap.newKeySet();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT world, x, z FROM chunks")) {
            while (rs.next()) index.add(new ChunkKey(rs.getString(1), rs.getInt(2), rs.getInt(3)));
        }
        chunkIndex = index;
        lang.logInfo("log.database.opened", file.getFileName());
    }

    public synchronized boolean isOpen() {
        try {
            return connection != null && !connection.isClosed();
        } catch (SQLException e) {
            return false;
        }
    }

    /** Closes the connection (SQLite checkpoints and removes the WAL file on close). */
    public synchronized void close() {
        chunkIndex = null;
        if (connection == null) return;
        try {
            if (!connection.isClosed()) {
                connection.close();
                if (!readOnly) lang.logInfo("log.database.closed");
            }
        } catch (SQLException e) {
            lang.logWarning("log.database.error-closing", e.getMessage());
        }
    }

    /**
     * Flushes the write-ahead log into the main file. Must run before any file copy of an
     * open database, otherwise recent snapshots would be missing from the copy.
     */
    public synchronized boolean checkpoint() {
        if (!isOpen()) return false;
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            return true;
        } catch (SQLException e) {
            lang.logWarning("log.database.checkpoint-failed", e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------ chunks

    /** Stores a chunk snapshot; an existing one is replaced. */
    public synchronized void saveChunk(String world, int x, int z, Snapshot snapshot) throws SQLException {
        byte[] data = encode(snapshot);
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO chunks (world, x, z, biomes, timestamp) VALUES (?, ?, ?, ?, ?)")) {
            ps.setString(1, world);
            ps.setInt(2, x);
            ps.setInt(3, z);
            ps.setBytes(4, data);
            ps.setLong(5, System.currentTimeMillis());
            ps.executeUpdate();
        }
        if (chunkIndex != null) chunkIndex.add(new ChunkKey(world, x, z));
    }

    /** @return the chunk snapshot, or {@code null} if the chunk is not stored */
    public synchronized Snapshot loadChunk(String world, int x, int z) throws SQLException {
        byte[] data = loadBlob(world, x, z);
        return data == null ? null : decode(data);
    }

    /** Reads only the header of a chunk snapshot; {@code null} if the chunk is not stored. */
    public synchronized Snapshot.Layout loadLayout(String world, int x, int z) throws SQLException {
        byte[] data = loadBlob(world, x, z);
        if (data == null) return null;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return readHeader(in);
        } catch (IOException e) {
            throw new SQLException("Unreadable snapshot header: " + e.getMessage(), e);
        }
    }

    public synchronized boolean hasChunk(String world, int x, int z) throws SQLException {
        if (connection == null || connection.isClosed()) throw new SQLException("Database is closed");
        if (chunkIndex != null) return chunkIndex.contains(new ChunkKey(world, x, z));
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM chunks WHERE world = ? AND x = ? AND z = ? LIMIT 1")) {
            bind(ps, world, x, z);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Deletes a chunk snapshot and its player placements (after a successful restore). */
    public synchronized void deleteChunk(String world, int x, int z) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM chunks WHERE world = ? AND x = ? AND z = ?")) {
            bind(ps, world, x, z);
            ps.executeUpdate();
        }
        if (chunkIndex != null) chunkIndex.remove(new ChunkKey(world, x, z));
        try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM placed_columns WHERE world = ? AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?")) {
            bindColumns(ps, world, x, z);
            ps.executeUpdate();
        }
    }

    public synchronized int getChunkCount() throws SQLException {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM chunks")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    /** Coordinates of all stored chunks. */
    public synchronized List<ChunkCoords> getAllChunks() throws SQLException {
        List<ChunkCoords> result = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT world, x, z FROM chunks")) {
            while (rs.next()) result.add(new ChunkCoords(rs.getString(1), rs.getInt(2), rs.getInt(3)));
        }
        return result;
    }

    /** Deletes all snapshots, placements, border masks and formed positions and compacts the file. */
    public synchronized void clearAll() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("DELETE FROM chunks");
            stmt.execute("DELETE FROM placed_columns");
            stmt.execute("DELETE FROM border_masks");
            stmt.execute("DELETE FROM formed_blocks");
            if (chunkIndex != null) chunkIndex.clear();
            stmt.execute("VACUUM");
        }
        lang.logInfo("log.database.cleared");
    }

    /** Size on disk in bytes (main file plus write-ahead log). */
    public long getDatabaseSize() {
        long size = 0;
        try {
            if (Files.exists(file)) size += Files.size(file);
            Path wal = file.resolveSibling(file.getFileName() + "-wal");
            if (Files.exists(wal)) size += Files.size(wal);
        } catch (IOException ignored) {
            // size is informational only
        }
        return size;
    }

    // ------------------------------------------------------------ neighbour masks

    /** Stores the pre-event surface masks of a neighbour chunk; an existing record is kept. */
    public synchronized void saveBorderMasks(String world, int chunkX, int chunkZ, byte[] snow, byte[] ice) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO border_masks (world, x, z, snow, ice) VALUES (?, ?, ?, ?, ?)")) {
            bind(ps, world, chunkX, chunkZ);
            ps.setBytes(4, snow);
            ps.setBytes(5, ice);
            ps.executeUpdate();
        }
    }

    /** @return {snowMask, iceMask} recorded for a neighbour chunk, or {@code null} */
    public synchronized byte[][] getBorderMasks(String world, int chunkX, int chunkZ) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT snow, ice FROM border_masks WHERE world = ? AND x = ? AND z = ?")) {
            bind(ps, world, chunkX, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new byte[][]{rs.getBytes(1), rs.getBytes(2)} : null;
            }
        }
    }

    // ------------------------------------------------------------ formed snow/ice

    /** Adds recorded positions to the chunk's record. */
    public synchronized void mergeFormed(String world, int chunkX, int chunkZ, int[] positions) throws SQLException {
        int[] existing = loadFormed(world, chunkX, chunkZ);
        int[] merged = existing == null ? positions : FormedBlocks.union(existing, positions);
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR REPLACE INTO formed_blocks (world, x, z, data) VALUES (?, ?, ?, ?)")) {
            bind(ps, world, chunkX, chunkZ);
            ps.setBytes(4, FormedBlocks.encode(merged));
            ps.executeUpdate();
        }
    }

    /** @return the recorded positions of a chunk ({@link FormedBlocks#pack}), or {@code null} if none */
    public synchronized int[] loadFormed(String world, int chunkX, int chunkZ) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT data FROM formed_blocks WHERE world = ? AND x = ? AND z = ?")) {
            bind(ps, world, chunkX, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? FormedBlocks.decode(rs.getBytes(1)) : null;
            }
        }
    }

    /** Forgets the recorded positions of a chunk (after its restore). */
    public synchronized void deleteFormed(String world, int chunkX, int chunkZ) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM formed_blocks WHERE world = ? AND x = ? AND z = ?")) {
            bind(ps, world, chunkX, chunkZ);
            ps.executeUpdate();
        }
    }

    /** Chunks with recorded positions but no snapshot (neighbours the snow spilled into). */
    public synchronized List<ChunkCoords> getFormedOnlyChunks() throws SQLException {
        List<ChunkCoords> result = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT f.world, f.x, f.z FROM formed_blocks f "
                     + "WHERE NOT EXISTS (SELECT 1 FROM chunks c WHERE c.world = f.world AND c.x = f.x AND c.z = f.z)")) {
            while (rs.next()) result.add(new ChunkCoords(rs.getString(1), rs.getInt(2), rs.getInt(3), true));
        }
        return result;
    }

    // ------------------------------------------------------------ player placements

    /** Records that a player placed snow or ice in this block column. */
    public synchronized void markPlaced(String world, int blockX, int blockZ) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO placed_columns (world, x, z) VALUES (?, ?, ?)")) {
            bind(ps, world, blockX, blockZ);
            ps.executeUpdate();
        }
    }

    /** @return column mask of player placements inside the chunk, or {@code null} if none */
    public synchronized byte[] getPlacedMask(String world, int chunkX, int chunkZ) throws SQLException {
        byte[] mask = null;
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT x, z FROM placed_columns WHERE world = ? AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?")) {
            bindColumns(ps, world, chunkX, chunkZ);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (mask == null) mask = new byte[Snapshot.MASK_BYTES];
                    Snapshot.setBit(mask, rs.getInt(1), rs.getInt(2));
                }
            }
        }
        return mask;
    }

    // ------------------------------------------------------------ encoding

    private byte[] loadBlob(String world, int x, int z) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT biomes FROM chunks WHERE world = ? AND x = ? AND z = ?")) {
            bind(ps, world, x, z);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBytes(1) : null;
            }
        }
    }

    private static void bind(PreparedStatement ps, String world, int x, int z) throws SQLException {
        ps.setString(1, world);
        ps.setInt(2, x);
        ps.setInt(3, z);
    }

    private static void bindColumns(PreparedStatement ps, String world, int chunkX, int chunkZ) throws SQLException {
        int minX = chunkX << 4, minZ = chunkZ << 4;
        ps.setString(1, world);
        ps.setInt(2, minX);
        ps.setInt(3, minX + 15);
        ps.setInt(4, minZ);
        ps.setInt(5, minZ + 15);
    }

    static byte[] encode(Snapshot snapshot) {
        if (snapshot.layers() == 0) throw new IllegalArgumentException("snapshot without layers");
        Snapshot.Layout layout = snapshot.layout();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            int layers = snapshot.layers();
            out.write(layout.blockPrecise() ? FORMAT_BLOCKS_MASKS : FORMAT_CELLS_MASKS);
            out.write((layers >> 8) & 0xFF);
            out.write(layers & 0xFF);
            out.write((snapshot.yStart() >> 8) & 0xFF);
            out.write(snapshot.yStart() & 0xFF);
            out.write(snapshot.yStep() & 0xFF);
            out.write(mask(snapshot.snowMask()));
            out.write(mask(snapshot.iceMask()));
            String[] palette = snapshot.palette();
            if (layout.blockPrecise()) {
                if (palette.length == 0 || palette.length > 0xFFFF) throw new IllegalStateException("Invalid palette size " + palette.length);
                out.write((palette.length >> 8) & 0xFF);
                out.write(palette.length & 0xFF);
                for (String key : palette) writeKey(out, key);
                boolean wide = palette.length > 256;
                for (short index : snapshot.biomes()) {
                    if ((index & 0xFFFF) >= palette.length) throw new IllegalStateException("Palette index out of range");
                    if (wide) out.write((index >> 8) & 0xFF);
                    out.write(index & 0xFF);
                }
            } else {
                for (short index : snapshot.biomes()) writeKey(out, palette[index & 0xFFFF]);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    private static void writeKey(GZIPOutputStream out, String value) throws IOException {
        byte[] key = value.getBytes(StandardCharsets.UTF_8);
        if (key.length == 0 || key.length > MAX_KEY_LENGTH) throw new IllegalStateException("Invalid biome key: " + value);
        out.write(key.length);
        out.write(key);
    }

    private static String readKey(InputStream in) throws IOException, SQLException {
        int length = in.read();
        if (length <= 0 || length > MAX_KEY_LENGTH) throw new SQLException("Corrupt snapshot - invalid key length " + length);
        byte[] key = in.readNBytes(length);
        if (key.length != length) throw new SQLException("Corrupt snapshot - truncated biome key");
        return new String(key, StandardCharsets.UTF_8);
    }

    private static Snapshot.Layout readHeader(InputStream in) throws IOException, SQLException {
        byte[] h = in.readNBytes(6);
        if (h.length < 6) throw new SQLException("Corrupt snapshot - unexpected end of header");
        int format = h[0] & 0xFF;
        if (format != FORMAT_CELLS_MASKS && format != FORMAT_BLOCKS_MASKS) {
            throw new SQLException("Unsupported snapshot format 0x" + Integer.toHexString(format));
        }
        int layers = ((h[1] & 0xFF) << 8) | (h[2] & 0xFF);
        int yStart = (short) (((h[3] & 0xFF) << 8) | (h[4] & 0xFF));
        int yStep = h[5] & 0xFF;
        if (yStep == 0 || layers == 0) throw new SQLException("Corrupt snapshot - invalid layout");
        return new Snapshot.Layout(yStart, yStep, layers, format == FORMAT_BLOCKS_MASKS);
    }

    static Snapshot decode(byte[] data) throws SQLException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            Snapshot.Layout layout = readHeader(in);
            byte[] snow = in.readNBytes(Snapshot.MASK_BYTES);
            byte[] ice = in.readNBytes(Snapshot.MASK_BYTES);
            if (snow.length != Snapshot.MASK_BYTES || ice.length != Snapshot.MASK_BYTES) {
                throw new SQLException("Corrupt snapshot - unexpected end of surface masks");
            }
            if (layout.blockPrecise()) {
                byte[] p = in.readNBytes(2);
                if (p.length != 2) throw new SQLException("Corrupt snapshot - unexpected end of palette");
                int size = ((p[0] & 0xFF) << 8) | (p[1] & 0xFF);
                if (size == 0) throw new SQLException("Corrupt snapshot - empty palette");
                String[] palette = new String[size];
                for (int i = 0; i < size; i++) palette[i] = readKey(in);
                int count = layout.layers() * Snapshot.COLUMNS;
                boolean wide = size > 256;
                byte[] raw = in.readNBytes(wide ? count * 2 : count);
                if (raw.length != (wide ? count * 2 : count)) throw new SQLException("Corrupt snapshot - truncated biome data");
                short[] biomes = new short[count];
                for (int i = 0; i < count; i++) {
                    int index = wide ? ((raw[2 * i] & 0xFF) << 8) | (raw[2 * i + 1] & 0xFF) : raw[i] & 0xFF;
                    if (index >= size) throw new SQLException("Corrupt snapshot - palette index out of range");
                    biomes[i] = (short) index;
                }
                return new Snapshot(palette, biomes, layout, snow, ice);
            }
            int count = layout.layers() * Snapshot.CELLS;
            Map<String, Short> indices = new LinkedHashMap<>();
            short[] biomes = new short[count];
            for (int i = 0; i < count; i++) {
                String key = readKey(in);
                biomes[i] = indices.computeIfAbsent(key, k -> (short) indices.size());
            }
            return new Snapshot(indices.keySet().toArray(new String[0]), biomes, layout, snow, ice);
        } catch (IOException e) {
            throw new SQLException("Unreadable snapshot: " + e.getMessage(), e);
        }
    }

    private static byte[] mask(byte[] mask) {
        return mask != null && mask.length == Snapshot.MASK_BYTES ? mask : new byte[Snapshot.MASK_BYTES];
    }

    /**
     * Chunk coordinates stored in the database.
     *
     * @param formedOnly no snapshot, only recorded snow/ice ({@link #getFormedOnlyChunks})
     */
    public record ChunkCoords(String world, int x, int z, boolean formedOnly) {
        public ChunkCoords(String world, int x, int z) {
            this(world, x, z, false);
        }
    }
}
