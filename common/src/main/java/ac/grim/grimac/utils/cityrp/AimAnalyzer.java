package ac.grim.grimac.utils.cityrp;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * Finds a camera that is steered by a program instead of a hand. Fed once per client tick with the shooter's look and
 * the players around them, as that client saw them; pure math, no server access, one instance per shooter.
 * <ul>
 *     <li>Follow: an aimbot turns by a fixed share of the angle that is left (all of it for a hard lock, less for a
 *     smoothed one). Over a short window that rule explains its turns almost completely. A hand reacts late and is
 *     noisy, so a large part stays unexplained. A window only counts while the turn speed changes: a constant turn
 *     looks the same for both.</li>
 *     <li>Match: the turn equals the target's own movement across the view in the same tick, plus a fixed share of the
 *     miss. Works at constant speed and within 0.4 seconds. In real play (2026-12-22) a hand never came below 0.098,
 *     an aimbot stayed near 0, also with its smoothing on.</li>
 *     <li>Snap: from rest onto a body in a single client tick and dead still again (or straight back). A hand needs
 *     several ticks for a large turn.</li>
 * </ul>
 * Evidence adds up across targets and fights and fades with time, so short fights count too.
 */
public final class AimAnalyzer {

    public enum Finding { NONE, FOLLOW, SNAP }

    public record Settings(double maxDistance, double maxUnexplained, double maxMismatch, double followLimit, double followFadePerMinute,
                           double snapTurn, double snapLimit, double snapFadePerMinute) {
        public static final Settings DEFAULT = new Settings(96, 0.18, 0.04, 5, 3, 20, 3, 1);
    }

    private static final int WINDOW = 16, STEP = 4;
    private static final int MATCH_WINDOW = 8;
    /** Least turn speed (degrees per tick, root mean square) for a match: slower, mouse steps and rounding decide. */
    private static final double MIN_TURN = 0.1;
    private static final int RING = 32, MASK = RING - 1;
    /** Least change in turn speed (degrees per tick, standard deviation) that a window needs. */
    private static final double MIN_VARIATION = 0.35;
    /** A window whose average miss is larger than this is not aimed at the target. */
    private static final double MAX_MISS = 10;
    /** Cosine of 25 degrees: players further off the look are not measured (cheap, keeps crowds free). */
    private static final double AHEAD = 0.906;
    private static final double HALF_WIDTH = 0.3;
    private static final double TICKS_PER_MINUTE = 1200;
    /** Which past eye and target position the program may have used: {eye ticks back, target ticks back}. */
    private static final int[][] TIMINGS = {{0, 0}, {0, 1}, {1, 1}, {1, 2}};

    private static final class Target {
        final double[] x = new double[RING], low = new double[RING], high = new double[RING], z = new double[RING];
        int since, seen, evaluated, matched;
    }

    private final Int2ObjectMap<Target> targets = new Int2ObjectOpenHashMap<>();
    private final double[] eyeX = new double[RING], eyeY = new double[RING], eyeZ = new double[RING];
    /** Yaw without wrap-around, so differences are plain subtractions. */
    private final double[] yaw = new double[RING], pitch = new double[RING];
    private int tick, since;
    private double follow, snap;
    /** Horizontal look direction of this tick. */
    private double lookX, lookZ;
    private double lastUnexplained = Double.NaN, lastMismatch = Double.NaN;

    /** Forget the camera path (teleport, gun put away, menu opened) but keep the evidence. */
    public void interrupt() {
        since = tick + 1;
        targets.clear();
    }

    public void look(double x, double y, double z, float newYaw, float newPitch) {
        int prev = tick & MASK;
        tick++;
        int i = tick & MASK;
        eyeX[i] = x;
        eyeY[i] = y;
        eyeZ[i] = z;
        yaw[i] = tick == 1 ? newYaw : yaw[prev] + wrap(newYaw - yaw[prev]);
        pitch[i] = newPitch;
        if (since == 0) since = tick;
    }

    /** A player near the shooter this tick: feet position and body height. Call after {@link #look}. */
    public void target(int id, double x, double y, double z, double height) {
        Target t = targets.get(id);
        if (t == null) targets.put(id, t = new Target());
        if (t.seen != tick - 1) t.since = tick;
        t.seen = tick;
        int i = tick & MASK;
        t.x[i] = x;
        t.low[i] = y;
        t.high[i] = y + height;
        t.z[i] = z;
    }

    /** Judges the tick after every target was given. */
    public Finding evaluate(Settings s) {
        follow = Math.max(0, follow - s.followFadePerMinute() / TICKS_PER_MINUTE);
        snap = Math.max(0, snap - s.snapFadePerMinute() / TICKS_PER_MINUTE);
        if (targets.isEmpty()) return Finding.NONE;

        double best = Double.MAX_VALUE;
        boolean snapped = false;
        double rad = Math.toRadians(yaw[tick & MASK]);
        lookX = -Math.sin(rad);
        lookZ = Math.cos(rad);
        boolean mayFollow = tick - since >= WINDOW + 2 && turnVaries();
        double turned = tick - since >= MATCH_WINDOW + 3 ? turnSquares(MATCH_WINDOW) : 0;
        boolean mayMatch = turned >= MIN_TURN * MIN_TURN * MATCH_WINDOW;
        double mismatch = Double.MAX_VALUE;
        boolean maySnap = tick - since >= 4 && isSnap(s.snapTurn());
        for (var it = targets.values().iterator(); it.hasNext(); ) {
            Target t = it.next();
            if (t.seen != tick) {
                it.remove();
                continue;
            }
            if (mayFollow && tick - t.since >= WINDOW + 2 && tick - t.evaluated >= STEP) {
                t.evaluated = tick;
                if (isAhead(t)) best = Math.min(best, unexplained(t));
            }
            if (mayMatch && tick - t.since >= MATCH_WINDOW + 3 && tick - t.matched >= STEP) {
                t.matched = tick;
                if (isAhead(t)) mismatch = Math.min(mismatch, mismatch(t, turned));
            }
            if (maySnap && !snapped && tick - t.since >= 4) snapped = landedOn(t);
        }
        if (best != Double.MAX_VALUE) {
            lastUnexplained = best;
            // clearly below the limit counts fully, near it partly
            double max = s.maxUnexplained();
            if (best < max) follow += Math.min(1, (max - best) / (max * 0.5));
        }
        if (mismatch != Double.MAX_VALUE) {
            lastMismatch = mismatch;
            double max = s.maxMismatch();
            if (mismatch < max) follow += Math.min(1, (max - mismatch) / (max * 0.5));
        }
        if (follow >= s.followLimit()) {
            follow = 0;
            return Finding.FOLLOW;
        }
        if (snapped) {
            snap++;
            if (snap >= s.snapLimit()) {
                snap = 0;
                return Finding.SNAP;
            }
        }
        return Finding.NONE;
    }

    /** Share of the camera movement of the last judged window that no fixed rule explains (0 = a program). */
    public double lastUnexplained() {
        return lastUnexplained;
    }

    /** Part of the camera movement of the last matched window that does not go with the target (0 = a program). */
    public double lastMismatch() {
        return lastMismatch;
    }

    public double followScore() {
        return follow;
    }

    public double snapScore() {
        return snap;
    }

    private double turn(int ago) {
        return yaw[(tick - ago) & MASK] - yaw[(tick - ago - 1) & MASK];
    }

    private double turnSquares(int window) {
        double sq = 0;
        for (int a = 0; a < window; a++) sq += turn(a) * turn(a);
        return sq;
    }

    private double turnVariance() {
        double sum = 0, sq = 0;
        for (int a = 0; a < WINDOW; a++) {
            double d = turn(a);
            sum += d;
            sq += d * d;
        }
        return Math.max(0, sq / WINDOW - (sum / WINDOW) * (sum / WINDOW));
    }

    private boolean turnVaries() {
        return turnVariance() >= MIN_VARIATION * MIN_VARIATION;
    }

    private boolean isAhead(Target t) {
        int i = tick & MASK;
        double dx = t.x[i] - eyeX[i], dz = t.z[i] - eyeZ[i], along = dx * lookX + dz * lookZ;
        return along > 0 && along * along >= AHEAD * AHEAD * (dx * dx + dz * dz);
    }

    /** Fits turn = share * remaining + constant for each timing; returns the unexplained part of the best fit. */
    private double unexplained(Target t) {
        double variance = turnVariance(), best = Double.MAX_VALUE;
        for (int[] timing : TIMINGS) {
            double se = 0, sd = 0, see = 0, sed = 0, sdd = 0, miss = 0;
            for (int a = WINDOW - 1; a >= 0; a--) {
                int before = (tick - a - 1) & MASK;
                double e = wrap(bearing(t, tick - a - timing[0], tick - a - timing[1]) - yaw[before]);
                double d = turn(a);
                se += e;
                sd += d;
                see += e * e;
                sed += e * d;
                sdd += d * d;
                miss += Math.abs(e);
            }
            if (miss / WINDOW > MAX_MISS) continue;
            double varE = see / WINDOW - (se / WINDOW) * (se / WINDOW);
            double cov = sed / WINDOW - (se / WINDOW) * (sd / WINDOW);
            if (varE < 1e-6) continue;
            double share = cov / varE;
            if (share < 0.08 || share > 1.4) continue;
            double left = Math.max(0, variance - cov * share);
            best = Math.min(best, Math.sqrt(left / variance));
        }
        return best;
    }

    /** Compares each turn with the target's movement plus share * miss; returns the rest relative to the turns. */
    private double mismatch(Target t, double turned) {
        double best = Double.MAX_VALUE;
        for (int[] timing : TIMINGS) {
            double see = 0, sed = 0, sdd = 0, miss = 0;
            int first = tick - MATCH_WINDOW;
            double before = bearing(t, first - timing[0], first - timing[1]);
            for (int a = MATCH_WINDOW - 1; a >= 0; a--) {
                double now = bearing(t, tick - a - timing[0], tick - a - timing[1]);
                double e = wrap(before - yaw[(tick - a - 1) & MASK]);
                double d = turn(a) - wrap(now - before);
                before = now;
                see += e * e;
                sed += e * d;
                sdd += d * d;
                miss += Math.abs(e);
            }
            if (miss / MATCH_WINDOW > MAX_MISS / 2) continue;
            double share = see < 1e-9 ? 0 : Math.max(0, Math.min(1.2, sed / see));
            best = Math.min(best, Math.sqrt(Math.max(0, sdd - 2 * share * sed + share * share * see) / turned));
        }
        return best;
    }

    private double bearing(Target t, int eyeTick, int targetTick) {
        int e = eyeTick & MASK, i = targetTick & MASK;
        return Math.toDegrees(Math.atan2(eyeX[e] - t.x[i], t.z[i] - eyeZ[e]));
    }

    private double moved(int ago) {
        return Math.hypot(turn(ago), pitch[(tick - ago) & MASK] - pitch[(tick - ago - 1) & MASK]);
    }

    /** Rest, one big turn (last tick), then rest or exactly back this tick. */
    private boolean isSnap(double least) {
        double turned = moved(1);
        if (turned < least || moved(2) > 2 || moved(3) > 2) return false;
        double back = Math.hypot(yaw[tick & MASK] - yaw[(tick - 2) & MASK], pitch[tick & MASK] - pitch[(tick - 2) & MASK]);
        return moved(0) <= 2 || back <= turned * 0.1;
    }

    /** Whether the snap of last tick ended on this body, having started well away from it. */
    private boolean landedOn(Target t) {
        return miss(t, tick - 1, tick - 1) <= 1 && miss(t, tick - 2, tick - 1) > 3;
    }

    /** Distance of the look at lookTick from the body, in body half widths (at most the better of two target ticks). */
    private double miss(Target t, int lookTick, int at) {
        double best = Double.MAX_VALUE;
        for (int back = 0; back <= 1; back++) {
            int e = at & MASK, i = (at - back) & MASK;
            double flat = Math.max(0.5, Math.hypot(t.x[i] - eyeX[e], t.z[i] - eyeZ[e]));
            double radius = Math.toDegrees(Math.atan2(HALF_WIDTH, flat));
            double dYaw = Math.abs(wrap(bearing(t, at, at - back) - yaw[lookTick & MASK]));
            double p = pitch[lookTick & MASK];
            double top = -Math.toDegrees(Math.atan2(t.high[i] - eyeY[e], flat));
            double bottom = -Math.toDegrees(Math.atan2(t.low[i] - eyeY[e], flat));
            double dPitch = Math.max(0, Math.max(top - p, p - bottom));
            best = Math.min(best, Math.hypot(dYaw, dPitch) / radius);
        }
        return best;
    }

    private static double wrap(double deg) {
        deg %= 360;
        if (deg >= 180) deg -= 360;
        if (deg < -180) deg += 360;
        return deg;
    }
}
