package ac.grim.grimac.platform.bukkit.cityrp;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.GrimAbstractAPI;
import ac.grim.grimac.api.GrimUser;
import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Aim lock detection for players holding a Minefield Guns gun. Hits do not matter (hitting is easy); what an
 * aimbot gives away is how the camera follows a player. Every tick, while a target crosses the shooter's view,
 * the shooter's own turn is compared with the turn the target's movement asked for (target positions are taken
 * ping ticks back, as the shooter saw them):
 * <ul>
 *     <li>Lock: over a window of tracking ticks the median difference stays almost zero and the crosshair stays
 *     on the body center. A human over- and under-shoots, reacts late and jitters.</li>
 *     <li>Wall: the crosshair follows a moving player that is behind blocks for a long time.</li>
 * </ul>
 * Alert and log only, never a punishment. Shooters in a vehicle or with a CursorUI screen open are skipped
 * (their camera is turned by the server). Main thread only.
 */
final class GunAim {

    private static final int HISTORY = 20;
    private static final double HALF_WIDTH = 0.3;
    /** Aim point: upper body (feet + 1.3). */
    private static final double AIM_HEIGHT = 1.3;

    record Settings(boolean enabled, double maxDistance, double cone, double minTargetTurn, int window,
                    double maxResidual, double maxCenter, int wallTicks, long cooldownMs) {
        static Settings parse(ConfigurationSection c) {
            // an older cityrp.yml without the section gets the defaults
            if (c == null) c = new org.bukkit.configuration.MemoryConfiguration();
            return new Settings(c.getBoolean("enabled", true),
                    clamp(c.getDouble("max-distance", 96), 8, 256),
                    clamp(c.getDouble("cone", 6), 1, 45),
                    clamp(c.getDouble("min-target-turn", 1.2), 0.2, 45),
                    (int) clamp(c.getInt("lock.window", 40), 10, 400),
                    clamp(c.getDouble("lock.max-residual", 0.3), 0.01, 10),
                    clamp(c.getDouble("lock.max-center", 0.5), 0.05, 5),
                    (int) clamp(c.getInt("wall.ticks", 30), 5, 400),
                    (long) clamp(c.getLong("cooldown-seconds", 30), 0, 3600) * 1000L);
        }

        private static double clamp(double v, double lo, double hi) {
            return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
        }
    }

    /** Positions and rotation of one player over the last ticks, plus the analysis state when they aim. */
    private static final class Track {
        final double[] x = new double[HISTORY], y = new double[HISTORY], z = new double[HISTORY];
        World world;
        Player player;
        boolean armed, skip;
        int head = -1, size;
        float yaw, pitch, prevYaw, prevPitch;
        // tracking session
        UUID target;
        double[] residual;
        double[] center;
        double speedSum;
        int samples, wall;
        long alertAt;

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

        int at(int ago) {
            if (ago < 0 || ago >= size) return -1;
            return Math.floorMod(head - ago, HISTORY);
        }

        void reset() {
            target = null;
            samples = 0;
            wall = 0;
            speedSum = 0;
        }
    }

    private final Map<UUID, Track> tracks = new HashMap<>();
    /** This tick's online players, reused so the pair loop allocates nothing. */
    private final List<Track> active = new ArrayList<>();
    private Settings settings = Settings.parse(null);
    private final Predicate<Player> armed, skipped;

    GunAim(Predicate<Player> armed, Predicate<Player> skipped) {
        this.armed = armed;
        this.skipped = skipped;
    }

    void configure(Settings s) {
        settings = s;
        for (Track t : tracks.values()) {
            t.reset();
            t.residual = null;
        }
    }

    void quit(UUID id) {
        tracks.remove(id);
        active.removeIf(t -> t.player != null && t.player.getUniqueId().equals(id));
    }

    void clear() {
        tracks.clear();
        active.clear();
    }

    void tick() {
        Settings s = settings;
        if (!s.enabled()) return;
        active.clear();
        boolean anyArmed = false;
        for (Player p : Bukkit.getOnlinePlayers()) {
            Track tr = tracks.computeIfAbsent(p.getUniqueId(), k -> new Track());
            tr.record(p.getLocation());
            tr.player = p;
            // both are cached map reads, evaluated once per player per tick (not per pair)
            tr.skip = skipped.test(p) || p.getGameMode() == GameMode.SPECTATOR || p.isDead();
            tr.armed = !tr.skip && armed.test(p);
            anyArmed |= tr.armed;
            active.add(tr);
        }
        if (!anyArmed) return;
        for (Track me : active) {
            if (!me.armed || me.size < 2) {
                me.reset();
                continue;
            }
            analyse(s, me.player, me);
        }
    }

    private void analyse(Settings s, Player p, Track me) {
        Location eye = p.getEyeLocation();
        double ex = eye.getX(), ey = eye.getY(), ez = eye.getZ();
        int ago = Math.max(0, Math.min(HISTORY - 2, (int) Math.round(p.getPing() / 50.0)));
        double[] look = direction(me.yaw, me.pitch);

        // the player closest to the crosshair, as the shooter saw them (best cosine first, one acos at the end)
        Player best = null;
        double bestCos = Math.cos(Math.toRadians(s.cone())), bestDist = 1;
        Track bestTrack = null;
        double maxSq = s.maxDistance() * s.maxDistance();
        World world = p.getWorld();
        for (Track tr : active) {
            if (tr == me || tr.skip || tr.world != world) continue;
            int i = tr.at(ago);
            if (i < 0) continue;
            double dx = tr.x[i] - ex, dy = tr.y[i] + AIM_HEIGHT - ey, dz = tr.z[i] - ez;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq > maxSq || distSq < 4) continue;
            double dist = Math.sqrt(distSq);
            double cos = (look[0] * dx + look[1] * dy + look[2] * dz) / dist;
            if (cos > bestCos) {
                bestCos = cos;
                best = tr.player;
                bestTrack = tr;
                bestDist = dist;
            }
        }
        double bestErr = best == null ? Double.MAX_VALUE : Math.toDegrees(Math.acos(Math.min(1, bestCos)));
        double bestRadius = Math.toDegrees(Math.atan2(HALF_WIDTH, bestDist));
        if (best == null || bestErr > s.cone()) {
            me.reset();
            return;
        }
        if (!best.getUniqueId().equals(me.target)) {
            me.reset();
            me.target = best.getUniqueId();
        }

        // the turn the target's movement asked for vs the turn the shooter made, this tick
        int a = bestTrack.at(ago), b = bestTrack.at(ago + 1);
        if (b < 0) return;
        // the shooter's own eye one tick back, so their own movement is part of the asked turn too
        int m1 = me.at(1), m0 = me.at(0);
        double eyeUp = ey - me.y[m0];
        double[] now = bearing(ex, ey, ez, bestTrack, a);
        double[] before = bearing(me.x[m1], me.y[m1] + eyeUp, me.z[m1], bestTrack, b);
        double needYaw = wrap(now[0] - before[0]), needPitch = now[1] - before[1];
        double need = Math.hypot(needYaw, needPitch);
        if (need < s.minTargetTurn()) return; // target barely moves on screen: nothing to learn
        double madeYaw = wrap(me.yaw - me.prevYaw), madePitch = me.pitch - me.prevPitch;
        double residual = Math.hypot(madeYaw - needYaw, madePitch - needPitch);
        double center = bestErr / bestRadius;

        if (me.residual == null || me.residual.length != s.window()) {
            me.residual = new double[s.window()];
            me.center = new double[s.window()];
            me.samples = 0;
        }
        me.residual[me.samples % s.window()] = residual;
        me.center[me.samples % s.window()] = center;
        me.samples++;
        me.speedSum += need;

        long nowMs = System.currentTimeMillis();
        boolean cooled = nowMs - me.alertAt >= s.cooldownMs();

        // wall: following a moving player that is behind blocks
        if (center <= 1.0 && !visible(p, eye, bestTrack, a)) {
            if (++me.wall >= s.wallTicks() && cooled) {
                me.alertAt = nowMs;
                alert(p, "wall", String.format(Locale.ROOT, "followed %s behind blocks for %d ticks",
                        best.getName(), me.wall));
                me.wall = 0;
            }
        } else {
            me.wall = 0;
        }

        // lock: a full window of tracking with a near zero median difference, on the body center
        if (me.samples >= s.window()) {
            double medRes = median(me.residual), medCenter = median(me.center);
            if (medRes <= s.maxResidual() && medCenter <= s.maxCenter() && cooled) {
                me.alertAt = nowMs;
                alert(p, "lock", String.format(Locale.ROOT,
                        "tracked %s for %d ticks, median turn error %.2f°, %.0f%% from center, target %.1f°/tick",
                        best.getName(), s.window(), medRes, medCenter * 100, me.speedSum / me.samples));
            }
            if (me.samples >= s.window() * 4) { // keep the window sliding without the counter growing
                me.samples = s.window();
                me.speedSum = me.speedSum / 4;
            }
        }
    }

    private static boolean visible(Player p, Location eye, Track tr, int i) {
        Vector to = new Vector(tr.x[i] - eye.getX(), tr.y[i] + AIM_HEIGHT - eye.getY(), tr.z[i] - eye.getZ());
        double len = to.length();
        if (len < 0.5) return true;
        return p.getWorld().rayTraceBlocks(eye, to.multiply(1 / len), len, FluidCollisionMode.NEVER, true) == null;
    }

    private static double[] bearing(double ex, double ey, double ez, Track tr, int i) {
        double dx = tr.x[i] - ex, dy = tr.y[i] + AIM_HEIGHT - ey, dz = tr.z[i] - ez;
        double yaw = Math.toDegrees(Math.atan2(-dx, dz));
        double pitch = -Math.toDegrees(Math.atan2(dy, Math.hypot(dx, dz)));
        return new double[]{yaw, pitch};
    }

    private static void alert(Player shooter, String kind, String detail) {
        String label = kind.equals("wall") ? "duvar arkası takip" : "nişan kilidi";
        String text = "§bGrim §8» §f" + shooter.getName() + " §7şüpheli: §e" + label + " §8(" + detail + ")";
        GrimACBukkitLoaderPlugin.LOADER.getLogger().warning("[CityRP] aim " + kind + " " + shooter.getName() + ": " + detail);
        GrimAbstractAPI api = GrimAPI.INSTANCE.getExternalAPI();
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (!staff.hasPermission("grim.alerts")) continue;
            GrimUser user = api.getGrimUser(staff);
            if (user != null && api.getAlertManager().hasAlertsEnabled(user)) staff.sendMessage(text);
        }
    }

    // ------------------------------------------------------------------ math

    static double wrap(double deg) {
        deg %= 360;
        if (deg > 180) deg -= 360;
        if (deg < -180) deg += 360;
        return deg;
    }

    static double median(double[] v) {
        double[] c = v.clone();
        Arrays.sort(c);
        int n = c.length;
        return n % 2 == 1 ? c[n / 2] : (c[n / 2 - 1] + c[n / 2]) / 2;
    }

    static double[] direction(float yaw, float pitch) {
        double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
        double xz = Math.cos(p);
        return new double[]{-xz * Math.sin(y), -Math.sin(p), xz * Math.cos(y)};
    }

    static double[] normalize(double x, double y, double z) {
        double len = Math.sqrt(x * x + y * y + z * z);
        return new double[]{x / len, y / len, z / len};
    }

    static double angle(double[] a, double[] b) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot))));
    }
}
