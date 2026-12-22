package ac.grim.grimac.platform.bukkit.cityrp;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.GrimAbstractAPI;
import ac.grim.grimac.api.GrimUser;
import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.cityrp.AimAnalyzer;
import ac.grim.grimac.utils.collisions.datatypes.SimpleCollisionBox;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.util.Vector3d;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.logging.Level;

/**
 * Feeds {@link AimAnalyzer} for players who hold a Minefield Guns gun and alerts staff (alert and log only).
 * Runs on the player's netty thread, once per client tick, after Grim handled the packet: it sees every client tick
 * even when lag bunches them, and Grim's own picture of where that client draws the other players. Nothing of this
 * runs on the server's main thread.
 */
final class AimWatch extends PacketListenerAbstract {

    private static final long MAX_TRACE_BYTES = 20_000_000;

    private record Config(boolean enabled, boolean trace, long cooldownMs, AimAnalyzer.Settings limits) {
        static Config parse(ConfigurationSection c) {
            if (c == null) c = new MemoryConfiguration(); // a file without the section gets the defaults
            AimAnalyzer.Settings d = AimAnalyzer.Settings.DEFAULT;
            return new Config(c.getBoolean("enabled", true), c.getBoolean("trace", false),
                    (long) clamp(c.getDouble("cooldown-seconds", 10), 0, 3600) * 1000L,
                    new AimAnalyzer.Settings(
                            clamp(c.getDouble("max-distance", d.maxDistance()), 8, 256),
                            clamp(c.getDouble("follow.max-unexplained", d.maxUnexplained()), 0.01, 0.6),
                            clamp(c.getDouble("follow.max-mismatch", d.maxMismatch()), 0.005, 0.5),
                            clamp(c.getDouble("follow.limit", d.followLimit()), 1, 100),
                            clamp(c.getDouble("follow.fade-per-minute", d.followFadePerMinute()), 0, 100),
                            clamp(c.getDouble("snap.min-turn", d.snapTurn()), 8, 180),
                            clamp(c.getDouble("snap.limit", d.snapLimit()), 1, 100),
                            clamp(c.getDouble("snap.fade-per-minute", d.snapFadePerMinute()), 0, 100)));
        }

        private static double clamp(double v, double lo, double hi) {
            return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
        }
    }

    private static final class Watched {
        final AimAnalyzer analyzer = new AimAnalyzer();
        boolean active;
        long alertAt;
    }

    private final Map<UUID, Watched> watched = new ConcurrentHashMap<>();
    private final ArrayBlockingQueue<String> trace = new ArrayBlockingQueue<>(20_000);
    private final Predicate<UUID> armed;
    private volatile Config config = Config.parse(null);

    /** @param armed whether a player holds a gun and turns the camera themselves; read from netty threads */
    AimWatch(Predicate<UUID> armed) {
        super(PacketListenerPriority.MONITOR);
        this.armed = armed;
    }

    void configure(ConfigurationSection section) {
        config = Config.parse(section);
    }

    void quit(UUID id) {
        watched.remove(id);
    }

    void clear() {
        watched.clear();
        trace.clear();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        PacketTypeCommon type = event.getPacketType();
        boolean teleport = type == PacketType.Play.Client.TELEPORT_CONFIRM;
        if (type != PacketType.Play.Client.CLIENT_TICK_END && !teleport) return;
        Config c = config;
        UUID id = event.getUser().getUUID();
        if (!c.enabled() || id == null) return;
        if (!armed.test(id)) {
            Watched w = watched.get(id);
            if (w != null && w.active) {
                w.active = false;
                w.analyzer.interrupt();
            }
            return;
        }
        GrimPlayer player = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());
        if (player == null || player.gamemode == GameMode.SPECTATOR || player.inVehicle()) return;
        Watched w = watched.computeIfAbsent(id, k -> new Watched());
        if (teleport) {
            w.analyzer.interrupt();
            return;
        }
        w.active = true;
        tick(c, player, w);
    }

    private void tick(Config c, GrimPlayer player, Watched w) {
        AimAnalyzer a = w.analyzer;
        double eyeY = player.y + player.getEyeHeight();
        a.look(player.x, eyeY, player.z, player.yaw, player.pitch);
        double maxSq = c.limits().maxDistance() * c.limits().maxDistance();
        double nearest = 30;
        PacketEntity aimedAt = null;
        SimpleCollisionBox aimedBox = null;
        for (PacketEntity e : player.compensatedEntities.entityMap.values()) {
            if (e.getType() != EntityTypes.PLAYER || e.isDead || e.riding != null) continue;
            Vector3d at = e.trackedServerPosition.getPos();
            double dx = at.x - player.x, dz = at.z - player.z, sq = dx * dx + dz * dz;
            if (sq > maxSq || sq < 1) continue;
            SimpleCollisionBox box = e.getPossibleCollisionBoxes();
            double x = (box.minX + box.maxX) / 2, z = (box.minZ + box.maxZ) / 2;
            a.target(System.identityHashCode(e), x, box.minY, z, box.maxY - box.minY);
            if (c.trace()) {
                double off = Math.abs(Math.toDegrees(Math.atan2(player.x - x, z - player.z)) - player.yaw) % 360;
                off = Math.min(off, 360 - off);
                if (off < nearest) {
                    nearest = off;
                    aimedAt = e;
                    aimedBox = box;
                }
            }
        }
        AimAnalyzer.Finding found = a.evaluate(c.limits());
        if (aimedAt != null) {
            trace.offer(String.format(Locale.ROOT, "%d,%s,%.4f,%.4f,%.4f,%.4f,%.4f,%s,%.4f,%.4f,%.4f,%.4f,%.4f,%.3f,%.2f,%.2f,%.3f",
                    System.currentTimeMillis(), player.getName(), player.x, eyeY, player.z, player.yaw, player.pitch,
                    aimedAt.getUuid(), (aimedBox.minX + aimedBox.maxX) / 2, aimedBox.minY, aimedBox.maxY,
                    (aimedBox.minZ + aimedBox.maxZ) / 2, aimedBox.maxX - aimedBox.minX,
                    a.lastUnexplained(), a.followScore(), a.snapScore(), a.lastMismatch()));
        }
        if (found == AimAnalyzer.Finding.NONE) return;
        long now = System.currentTimeMillis();
        if (now - w.alertAt < c.cooldownMs()) return;
        w.alertAt = now;
        String detail = found == AimAnalyzer.Finding.FOLLOW
                ? String.format(Locale.ROOT, "elle açıklanamayan takip, sapma %%%.0f", Math.min(a.lastUnexplained(), a.lastMismatch()) * 100)
                : "tek tikte hedefe dönüş";
        String name = player.getName();
        Bukkit.getScheduler().runTask(GrimACBukkitLoaderPlugin.LOADER, () -> alert(name, found, detail));
    }

    private static void alert(String shooter, AimAnalyzer.Finding kind, String detail) {
        String label = kind == AimAnalyzer.Finding.SNAP ? "hedefe sıçrama" : "nişan kilidi";
        String text = "§bGrim §8» §f" + shooter + " §7şüpheli: §e" + label + " §8(" + detail + ")";
        GrimACBukkitLoaderPlugin.LOADER.getLogger().warning("[CityRP] aim " + kind + " " + shooter + ": " + detail);
        GrimAbstractAPI api = GrimAPI.INSTANCE.getExternalAPI();
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission("grim.alerts")) continue;
            GrimUser user = api.getGrimUser(staff);
            if (user != null && api.getAlertManager().hasAlertsEnabled(user)) staff.sendMessage(text);
        }
    }

    /** Writes what was traced since the last call to aim-trace.csv. Call off the main thread. */
    void flushTrace(Path folder) {
        if (trace.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        trace.drainTo(lines);
        Path file = folder.resolve("aim-trace.csv");
        try {
            if (Files.exists(file) && Files.size(file) > MAX_TRACE_BYTES) return;
            Files.write(file, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            GrimACBukkitLoaderPlugin.LOADER.getLogger().log(Level.WARNING, "[CityRP] aim-trace.csv could not be written", e);
        }
    }
}
