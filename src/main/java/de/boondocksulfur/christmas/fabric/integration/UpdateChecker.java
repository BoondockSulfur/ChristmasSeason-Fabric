package de.boondocksulfur.christmas.fabric.integration;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.cmd.Perms;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import net.minecraft.ChatFormatting;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerPlayer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Checks Modrinth for a newer Fabric release for the running Minecraft version (the Modrinth
 * project is shared with the Paper plugin, so versions are filtered by loader). Runs once
 * after startup and on demand; operators are notified on join with clickable links.
 */
public final class UpdateChecker {

    private static final String SLUG = "christmas-season";
    private static final String MODRINTH_URL = "https://modrinth.com/mod/" + SLUG;
    private static final String CURSEFORGE_URL = "https://www.curseforge.com/minecraft/mc-mods/" + SLUG;
    private static final long CACHE_MS = 30 * 60 * 1000L;

    private final ChristmasSeasonMod mod;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile String latest;
    private volatile long lastCheck;

    public UpdateChecker(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    public boolean isEnabled() {
        return mod.config().getBoolean("updateChecker.enabled", true);
    }

    public boolean isUpdateAvailable() {
        String l = latest;
        return l != null && isNewer(l, ChristmasSeasonMod.version());
    }

    public String latestVersion() {
        return latest;
    }

    /** Startup check five seconds after start; logs a notice to the console. */
    public void startAutoCheck() {
        if (!isEnabled()) return;
        mod.scheduler().runLater(100L, () -> check().thenAccept(found -> mod.scheduler().runSync(() -> {
            if (isUpdateAvailable()) {
                mod.lang().logInfo("log.update.available", ChristmasSeasonMod.version(), latest);
                mod.lang().logInfo("log.update.download", MODRINTH_URL, CURSEFORGE_URL);
            }
        })));
    }

    /**
     * Asks Modrinth for the newest release (cached for 30 minutes). Completes with that version,
     * with the running version if there is no release yet, or with {@code null} on failure.
     */
    public CompletableFuture<String> check() {
        if (latest != null && System.currentTimeMillis() - lastCheck < CACHE_MS) return CompletableFuture.completedFuture(latest);
        String loaders = URLEncoder.encode("[\"fabric\"]", StandardCharsets.UTF_8);
        String versions = URLEncoder.encode("[\"" + SharedConstants.getCurrentVersion().name() + "\"]", StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.modrinth.com/v2/project/" + SLUG
                        + "/version?loaders=" + loaders + "&game_versions=" + versions))
                .timeout(Duration.ofSeconds(5))
                .header("User-Agent", "ChristmasSeason/" + ChristmasSeasonMod.version() + " (Fabric)")
                .header("Accept", "application/json")
                .GET().build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).handle((response, error) -> {
            if (error != null || response.statusCode() != 200) {
                mod.lang().logWarning("log.update.check-failed");
                return null;
            }
            try {
                JsonArray list = JsonParser.parseString(response.body()).getAsJsonArray();
                for (JsonElement element : list) {
                    var version = element.getAsJsonObject();
                    if ("release".equals(version.get("version_type").getAsString())) {
                        latest = version.get("version_number").getAsString();
                        lastCheck = System.currentTimeMillis();
                        return latest;
                    }
                }
                // No Fabric release for this Minecraft version yet: nothing newer to offer
                latest = null;
                lastCheck = System.currentTimeMillis();
                return ChristmasSeasonMod.version();
            } catch (RuntimeException e) {
                mod.debug("Update check: unexpected answer from Modrinth: " + e.getMessage());
                return null;
            }
        });
    }

    /** Join notice for operators (three seconds after joining). */
    public void onJoin(ServerPlayer player) {
        if (!isEnabled() || !mod.config().getBoolean("updateChecker.notifyOps", true)) return;
        if (!Perms.check(player, Perms.ADMIN)) return;
        mod.scheduler().runLater(60L, () -> {
            if (!player.isRemoved() && isUpdateAvailable()) sendNotice(player);
        });
    }

    public void sendNotice(ServerPlayer player) {
        LanguageManager lang = mod.lang();
        player.sendSystemMessage(lang.get("update.header"));
        player.sendSystemMessage(lang.get("update.available"));
        player.sendSystemMessage(lang.get("update.current", ChristmasSeasonMod.version()));
        player.sendSystemMessage(lang.get("update.latest", latest));
        player.sendSystemMessage(lang.get("update.download"));
        player.sendSystemMessage(link("Modrinth", MODRINTH_URL));
        player.sendSystemMessage(link("CurseForge", CURSEFORGE_URL));
        player.sendSystemMessage(lang.get("update.footer"));
    }

    /** {@code /xmas update check}. */
    public void checkCommand(CommandSourceStack source) {
        LanguageManager lang = mod.lang();
        lang.send(source, "command.update.checking");
        check().thenAccept(found -> mod.scheduler().runSync(() -> {
            if (found == null) {
                lang.send(source, "command.update.failed");
            } else if (isUpdateAvailable()) {
                if (source.getPlayer() != null) {
                    sendNotice(source.getPlayer());
                } else {
                    lang.send(source, "command.update.available", ChristmasSeasonMod.version(), found);
                    lang.send(source, "command.update.links", MODRINTH_URL, CURSEFORGE_URL);
                }
            } else {
                lang.send(source, "command.update.up-to-date", ChristmasSeasonMod.version());
            }
        }));
    }

    private static Component link(String name, String url) {
        return Component.literal("  [" + name + "]").withStyle(style -> style.withColor(ChatFormatting.AQUA).withUnderlined(true)
                .withClickEvent(new ClickEvent.OpenUrl(URI.create(url)))
                .withHoverEvent(new HoverEvent.ShowText(Component.literal(url))));
    }

    /** Semantic comparison of MAJOR.MINOR.PATCH; suffixes like {@code -beta} or {@code +fabric} are ignored. */
    static boolean isNewer(String candidate, String current) {
        int[] a = parts(candidate), b = parts(current);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0, y = i < b.length ? b[i] : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int[] parts(String version) {
        String core = version.replaceFirst("^[vV]", "").split("[-+ ]")[0];
        String[] split = core.split("\\.");
        int[] out = new int[split.length];
        for (int i = 0; i < split.length; i++) {
            try {
                out[i] = Integer.parseInt(split[i].replaceAll("\\D.*", ""));
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
