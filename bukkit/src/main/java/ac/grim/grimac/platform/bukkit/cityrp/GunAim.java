package ac.grim.grimac.platform.bukkit.cityrp;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.GrimAbstractAPI;
import ac.grim.grimac.api.GrimUser;
import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Aim analysis for Minefield Guns shots. Guns hit by a server-side raycast, so Grim's combat checks never see
 * them; this looks at where the shooter aimed against where every other player was (as the shooter saw them,
 * that is ping ticks ago) and alerts staff. It never cancels a shot or punishes: alert and log only.
 * <ul>
 *     <li>Flick: a big turn in one tick that ends almost on a player's body center, again and again.</li>
 *     <li>Lock: a burst of shots that stays near the center of a moving target for many shots in a row.</li>
 * </ul>
 * Main thread only.
 */
final class GunAim {

    private static final int HISTORY = 20;
    /** Body half width used for the angular size of a target (blocks). */
    private static final double HALF_WIDTH = 0.3;
    private static final double BODY_LOW = 0.2, BODY_HIGH = 1.7;

    record Settings(boolean enabled, double maxDistance, double flickSnap, double flickCenter, double flickLimit,
                    double flickDecayPerMinute, double lockCenter, int lockStreak, double lockMinTurn, long lockGapMs) {
        static final Settings OFF = new Settings(false, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        static Settings parse(ConfigurationSection c) {
            // an older cityrp.yml without the section gets the defaults
            if (c == null) c = new org.bukkit.configuration.MemoryConfiguration();
            return new Settings(c.getBoolean("enabled", true),
                    clamp(c.getDouble("max-distance", 96), 8, 256),
                    clamp(c.getDouble("flick.min-turn", 25), 5, 180),
                    clamp(c.getDouble("flick.center", 0.35), 0.05, 1),
                    clamp(c.getDouble("flick.limit", 4), 1, 100),
                    clamp(c.getDouble("flick.decay-per-minute", 1), 0, 100),
                    clamp(c.getDouble("lock.center", 0.2), 0.02, 1),
                    (int) clamp(c.getInt("lock.streak", 12), 3, 200),
                    clamp(c.getDouble("lock.min-target-turn", 1.5), 0, 45),
                    (long) clamp(c.getLong("lock.max-gap-ms", 500), 50, 5000));
        }

        private static double clamp(double v, double lo, double hi) {
            return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
        }
    }

    /** Positions and rotation of one player over the last ticks. */
    private static final class Track {
        final double[] x = new double[HISTORY], y = new double[HISTORY], z = new double[HISTORY];
        World world;
        int head = -1, size;
        float yaw, pitch, prevYaw, prevPitch;
        // shooter state
        double flick;
        long flickAt;
        UUID lockTarget;
        int lockStreak;
        long lastShot;

        void record(Location l) {
            if (world != l.getWorld()) {
                world = l.getWorld();
                size = 0;
            }
            head = (head + 1) % HISTORY;
            x[head] = l.getX();
            y[head] = l.getY();
            z[head] = l.getZ();
            if (size < HISTORY) size++;
            prevYaw = yaw;
            prevPitch = pitch;
            yaw = l.getYaw();
            pitch = l.getPitch();
        }

        /** Index of the position {@code ago} ticks back, or -1. */
        int at(int ago) {
            if (ago < 0 || ago >= size) return -1;
            return Math.floorMod(head - ago, HISTORY);
        }
    }

    private final Map<UUID, Track> tracks = new HashMap<>();
    private Settings settings = Settings.OFF;

    void configure(Settings s) {
        settings = s;
    }

    void tick() {
        if (!settings.enabled()) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            tracks.computeIfAbsent(p.getUniqueId(), k -> new Track()).record(p.getLocation());
        }
    }

    void quit(UUID id) {
        tracks.remove(id);
    }

    void clear() {
        tracks.clear();
    }

    /** One gun shot (a right click while holding a gun). */
    void shot(Player shooter) {
        Settings s = settings;
        if (!s.enabled()) return;
        Track me = tracks.get(shooter.getUniqueId());
        if (me == null) return;
        Location eye = shooter.getEyeLocation();
        double ex = eye.getX(), ey = eye.getY(), ez = eye.getZ();
        double[] dir = direction(eye.getYaw(), eye.getPitch());
        int ping = Math.max(0, Math.min(HISTORY - 2, (int) Math.round(shooter.getPing() / 50.0)));

        // The player the shooter aimed closest to, measured in units of that player's angular half width.
        UUID best = null;
        double bestRel = Double.MAX_VALUE, bestTurn = 0;
        double maxSq = s.maxDistance() * s.maxDistance();
        for (Player t : shooter.getWorld().getPlayers()) {
            if (t == shooter || t.getGameMode() == GameMode.SPECTATOR || t.isDead()) continue;
            Track tr = tracks.get(t.getUniqueId());
            if (tr == null || tr.world != shooter.getWorld()) continue;
            for (int ago = Math.max(0, ping - 1); ago <= ping + 1; ago++) {
                int i = tr.at(ago);
                if (i < 0) continue;
                double dx = tr.x[i] - ex, dz = tr.z[i] - ez;
                double distSq = dx * dx + dz * dz;
                if (distSq > maxSq || distSq < 1) continue;
                double err = angleToSegment(ex, ey, ez, dir, tr.x[i], tr.y[i] + BODY_LOW, tr.y[i] + BODY_HIGH, tr.z[i]);
                double radius = Math.toDegrees(Math.atan2(HALF_WIDTH, Math.sqrt(distSq)));
                double rel = err / radius;
                if (rel < bestRel) {
                    bestRel = rel;
                    best = t.getUniqueId();
                    bestTurn = targetTurn(tr, ex, ez, ago);
                }
            }
        }

        long now = System.currentTimeMillis();
        // flick: decay, then count a large one-tick turn that ends near a body center
        if (me.flick > 0 && s.flickDecayPerMinute() > 0) {
            me.flick = Math.max(0, me.flick - (now - me.flickAt) / 60000.0 * s.flickDecayPerMinute());
        }
        me.flickAt = now;
        // the turn since the last sample(s): the shot may arrive before or after this tick's sample
        double turn = Math.max(angle(direction(me.yaw, me.pitch), dir), angle(direction(me.prevYaw, me.prevPitch), dir));
        if (best != null && turn >= s.flickSnap() && bestRel <= s.flickCenter()) {
            me.flick += 1;
            if (me.flick >= s.flickLimit()) {
                alert(shooter, "flick", String.format(Locale.ROOT, "turn %.0f°, %.0f%% from center, %.1f/%.0f",
                        turn, bestRel * 100, me.flick, s.flickLimit()));
                me.flick = s.flickLimit() / 2;
            }
        }

        // lock: consecutive shots near the center of the same moving target
        boolean burst = now - me.lastShot <= s.lockGapMs();
        me.lastShot = now;
        if (best != null && bestRel <= s.lockCenter() && bestTurn >= s.lockMinTurn()) {
            if (burst && best.equals(me.lockTarget)) me.lockStreak++;
            else me.lockStreak = 1;
            me.lockTarget = best;
            if (me.lockStreak >= s.lockStreak()) {
                alert(shooter, "lock", String.format(Locale.ROOT, "%d shots in a row within %.0f%% of center, target moving %.1f°/tick",
                        me.lockStreak, s.lockCenter() * 100, bestTurn));
                me.lockStreak = 0;
            }
        } else if (best == null || bestRel > s.lockCenter() * 2.5 || !best.equals(me.lockTarget)) {
            me.lockStreak = 0;
            me.lockTarget = null;
        }
    }

    /** How fast (degrees per tick) the target crossed the shooter's view around {@code ago} ticks back. */
    private static double targetTurn(Track tr, double ex, double ez, int ago) {
        int a = tr.at(ago), b = tr.at(ago + 1);
        if (a < 0 || b < 0) return 0;
        double ya = Math.atan2(tr.z[a] - ez, tr.x[a] - ex), yb = Math.atan2(tr.z[b] - ez, tr.x[b] - ex);
        double d = Math.abs(ya - yb);
        if (d > Math.PI) d = 2 * Math.PI - d;
        return Math.toDegrees(d);
    }

    private static void alert(Player shooter, String kind, String detail) {
        String text = "§bGrim §8» §f" + shooter.getName() + " §7silah nişanı şüpheli (§e" + kind + "§7): " + detail;
        GrimACBukkitLoaderPlugin.LOADER.getLogger().warning("[CityRP] aim " + kind + " " + shooter.getName() + ": " + detail);
        GrimAbstractAPI api = GrimAPI.INSTANCE.getExternalAPI();
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission("grim.alerts")) continue;
            GrimUser user = api.getGrimUser(staff);
            if (user != null && api.getAlertManager().hasAlertsEnabled(user)) staff.sendMessage(text);
        }
    }

    // ------------------------------------------------------------------ geometry

    static double[] direction(float yaw, float pitch) {
        double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
        double xz = Math.cos(p);
        return new double[]{-xz * Math.sin(y), -Math.sin(p), xz * Math.cos(y)};
    }

    static double angle(double[] a, double[] b) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot))));
    }

    /** Angle (degrees) between the look ray and the nearest point of a vertical segment (the target's body axis). */
    static double angleToSegment(double ex, double ey, double ez, double[] dir, double tx, double y0, double y1, double tz) {
        // the point of the axis closest to the ray, clamped to the body
        double dx = tx - ex, dz = tz - ez;
        double horiz = dir[0] * dx + dir[2] * dz;
        double xzSq = Math.max(1e-6, dir[0] * dir[0] + dir[2] * dir[2]);
        double yOnRay = ey + dir[1] * Math.max(0, horiz) / xzSq;
        double ty = Math.max(y0, Math.min(y1, yOnRay));
        double vx = tx - ex, vy = ty - ey, vz = tz - ez;
        double len = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (len < 1e-6) return 0;
        return angle(dir, new double[]{vx / len, vy / len, vz / len});
    }
}
