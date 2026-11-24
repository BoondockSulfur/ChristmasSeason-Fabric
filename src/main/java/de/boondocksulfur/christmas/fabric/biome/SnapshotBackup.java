package de.boondocksulfur.christmas.fabric.biome;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Backups of the biome snapshot database, stored in {@code <world>/christmas_backups/}.
 *
 * <ul>
 *   <li>SAFE - written by {@code /xmas on} before any chunk changes; always overwritten</li>
 *   <li>timestamp - written by {@code /xmas off} before the restore and by {@code /xmas backup create}; rotated</li>
 *   <li>EMERGENCY - written when the server stops while the event is active; rotated</li>
 * </ul>
 *
 * <p>Copies use {@code VACUUM INTO}, which reads a consistent state including the write-ahead
 * log, so backups can run on a worker thread while snapshots are written.
 */
public final class SnapshotBackup {

    private static final int MAX_BACKUPS = 5;
    private static final int MAX_EMERGENCY_BACKUPS = 3;
    private static final String SAFE_NAME = "biome_snapshot_SAFE.db";
    private static final String TIMESTAMP_PREFIX = "biome_snapshot_backup_";
    private static final String EMERGENCY_PREFIX = "biome_snapshot_EMERGENCY_";
    private static final String REPLACED_PREFIX = "biome_snapshot_REPLACED_";
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final ChristmasSeasonMod mod;
    private final LanguageManager lang;

    public SnapshotBackup(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.lang = mod.lang();
    }

    private Path backupDir() {
        MinecraftServer server = mod.server();
        Path root = server != null ? server.getWorldPath(LevelResource.ROOT) : mod.dataFolder();
        return root.resolve("christmas_backups").normalize();
    }

    private Path dbFile() {
        return mod.biomes().databaseFile();
    }

    public boolean hasDatabaseFile() {
        return Files.exists(dbFile());
    }

    public boolean hasSafeBackup() {
        return Files.exists(backupDir().resolve(SAFE_NAME));
    }

    // ---------------------------------------------------------------- copying

    /**
     * Writes a consistent copy of the database to {@code target}; the previous file is only
     * replaced once the copy is complete. A database SQLite cannot read is copied as a plain
     * file, so even a damaged state is preserved.
     */
    private void copyDatabase(Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile().toAbsolutePath());
             Statement stmt = connection.createStatement()) {
            stmt.execute("VACUUM INTO '" + temp.toAbsolutePath().toString().replace("'", "''") + "'");
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (SQLException e) {
            mod.debug("VACUUM INTO failed, copying the file: " + e.getMessage());
            Files.deleteIfExists(temp);
            mod.biomes().checkpointDatabase();
            Files.copy(dbFile(), target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static long sizeKb(Path file) {
        try {
            return Files.size(file) / 1024;
        } catch (IOException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- creating

    /** SAFE backup before {@code /xmas on} changes chunks. */
    public synchronized boolean createSafeBackup() {
        if (!hasDatabaseFile()) return false;
        Path target = backupDir().resolve(SAFE_NAME);
        try {
            copyDatabase(target);
            lang.logInfo("log.backup.safe-created", backupDir().getFileName(), sizeKb(target));
            return true;
        } catch (IOException e) {
            lang.logWarning("log.backup.error-creating-safe", e.getMessage());
            return false;
        }
    }

    /** Timestamped backup ({@code biome_snapshot_backup_YYYYMMDD_HHMMSS.db}), rotated. */
    public synchronized boolean createTimestampBackup() {
        if (!hasDatabaseFile()) return false;
        String timestamp = LocalDateTime.now().format(TIMESTAMP);
        Path target = backupDir().resolve(TIMESTAMP_PREFIX + timestamp + ".db");
        try {
            copyDatabase(target);
            lang.logInfo("log.backup.timestamp-created", timestamp, sizeKb(target));
            rotateBackups();
            return true;
        } catch (IOException e) {
            lang.logWarning("log.backup.error-creating-timestamp", e.getMessage());
            return false;
        }
    }

    /** EMERGENCY backup when the server stops during the event; runs after the database was closed. */
    public synchronized boolean createEmergencyBackup() {
        if (!hasDatabaseFile()) return false;
        Path target = backupDir().resolve(EMERGENCY_PREFIX + LocalDateTime.now().format(TIMESTAMP) + ".db");
        try {
            copyDatabase(target);
            lang.logWarning("log.backup.emergency-created", target.getFileName(), sizeKb(target));
            List<Path> emergencies = list(EMERGENCY_PREFIX);
            for (int i = 0; i < emergencies.size() - MAX_EMERGENCY_BACKUPS; i++) delete(emergencies.get(i));
            return true;
        } catch (IOException e) {
            lang.logError("log.backup.error-creating-emergency", e.getMessage());
            return false;
        }
    }

    /** Keeps the newest {@value #MAX_BACKUPS} timestamp backups; the largest one is never deleted. */
    private void rotateBackups() {
        List<Path> backups = list(TIMESTAMP_PREFIX);
        int toDelete = backups.size() - MAX_BACKUPS;
        if (toDelete <= 0) return;
        Path largest = backups.stream().max(Comparator.comparingLong(SnapshotBackup::sizeKb)).orElse(null);
        for (int i = 0; i < backups.size() && toDelete > 0; i++) {
            if (backups.get(i).equals(largest)) continue;
            if (delete(backups.get(i))) toDelete--;
        }
    }

    private boolean delete(Path file) {
        try {
            Files.delete(file);
            return true;
        } catch (IOException e) {
            lang.logWarning("log.backup.error-deleting", file.getFileName());
            return false;
        }
    }

    // ---------------------------------------------------------------- listing

    /** Backups with the given prefix, oldest first (the name contains the timestamp). */
    private List<Path> list(String prefix) {
        List<Path> result = new ArrayList<>();
        Path dir = backupDir();
        if (!Files.isDirectory(dir)) return result;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, prefix + "*.db")) {
            stream.forEach(result::add);
        } catch (IOException e) {
            mod.debug("Could not list backups: " + e.getMessage());
        }
        result.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return result;
    }

    public int countRotatingBackups() {
        return list(TIMESTAMP_PREFIX).size() + list(EMERGENCY_PREFIX).size();
    }

    public boolean hasTimestampBackups() {
        return !list(TIMESTAMP_PREFIX).isEmpty();
    }

    public int countEmergencyBackups() {
        return list(EMERGENCY_PREFIX).size();
    }

    /** All backups keyed by their ID: SAFE, the timestamp, or EMERGENCY_&lt;timestamp&gt;. */
    public Map<String, Path> listAll() {
        Map<String, Path> all = new LinkedHashMap<>();
        Path safe = backupDir().resolve(SAFE_NAME);
        if (Files.exists(safe)) all.put("SAFE", safe);
        for (Path p : list(TIMESTAMP_PREFIX)) all.put(strip(p, TIMESTAMP_PREFIX), p);
        for (Path p : list(EMERGENCY_PREFIX)) all.put("EMERGENCY_" + strip(p, EMERGENCY_PREFIX), p);
        return all;
    }

    private static String strip(Path file, String prefix) {
        String name = file.getFileName().toString();
        return name.substring(prefix.length(), name.length() - ".db".length());
    }

    /** Resolves a backup ID: the 1-based index from {@code /xmas backup list} or the name. */
    public Path resolve(String id) {
        Map<String, Path> all = listAll();
        try {
            int index = Integer.parseInt(id) - 1;
            return index >= 0 && index < all.size() ? new ArrayList<>(all.values()).get(index) : null;
        } catch (NumberFormatException e) {
            return all.get(id);
        }
    }

    // ---------------------------------------------------------------- restoring

    /**
     * Replaces the active database with a backup; the current one is kept as
     * {@code biome_snapshot_REPLACED_<timestamp>.db}. The caller ensures the event is off
     * and no restore is running.
     */
    public synchronized boolean restoreBackup(Path backup) {
        if (!Files.exists(backup)) {
            lang.logWarning("log.backup.file-not-found", backup.getFileName());
            return false;
        }
        try {
            mod.biomes().stop(true);
            // Merge and remove a leftover WAL so it cannot be replayed onto the new file
            mod.biomes().checkpointDatabase();
            Path db = dbFile();
            if (Files.exists(db)) {
                Files.copy(db, backupDir().resolve(REPLACED_PREFIX + LocalDateTime.now().format(TIMESTAMP) + ".db"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            Files.copy(backup, db, StandardCopyOption.REPLACE_EXISTING);
            lang.logInfo("log.backup.restored", backup.getFileName(), sizeKb(db));
            return true;
        } catch (IOException e) {
            lang.logError("log.backup.error-restoring", e.getMessage());
            return false;
        }
    }

    /** Deletes all timestamp and emergency backups (SAFE is kept). */
    public synchronized int clearAll() {
        int deleted = 0;
        for (Path p : list(TIMESTAMP_PREFIX)) if (delete(p)) deleted++;
        for (Path p : list(EMERGENCY_PREFIX)) if (delete(p)) deleted++;
        lang.logInfo("log.backup.cleared", deleted);
        return deleted;
    }
}
