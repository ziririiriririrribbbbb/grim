package ac.grim.grimac.utils.cityrp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Simulated fights: strafing players seen through the client's interpolation, aimed at by a hand or by a program. */
class AimAnalyzerTest {

    enum Bot { HARD, ONE_TICK_LATE, OFFSET, MOUSE_STEPS, SMOOTH_HALF, SMOOTH_SLOW, SPEED_LIMIT, PER_FRAME_144, PER_FRAME_60, GLIDE }

    /** A player walking with Minecraft ground friction and random strafes. */
    private static final class Walker {
        final Random r;
        final double homeX, homeZ;
        double x, z, vx, vz, dirX, dirZ;
        int left;

        Walker(Random r, double x, double z) {
            this.r = r;
            this.homeX = this.x = x;
            this.homeZ = this.z = z;
        }

        void tick(double speed) {
            if (left-- <= 0) {
                double a = r.nextInt(8) * Math.PI / 4;
                if (Math.hypot(x - homeX, z - homeZ) > 3) a = Math.atan2(homeZ - z, homeX - x);
                boolean stop = r.nextInt(10) == 0;
                dirX = stop ? 0 : Math.cos(a);
                dirZ = stop ? 0 : Math.sin(a);
                left = 6 + r.nextInt(24);
            }
            vx = vx * 0.546 + dirX * speed * 0.454;
            vz = vz * 0.546 + dirZ * speed * 0.454;
            x += vx;
            z += vz;
        }
    }

    /** What the shooter's client shows: a position every 2 ticks, approached in 3 steps. */
    private static final class Seen {
        double x, z, px, pz, goalX, goalZ;
        int steps;

        void tick(int t, Walker w) {
            px = x;
            pz = z;
            if (t % 2 == 0) {
                goalX = w.x;
                goalZ = w.z;
                steps = 3;
            }
            if (steps > 0) {
                x += (goalX - x) / steps;
                z += (goalZ - z) / steps;
                steps--;
            }
        }
    }

    /**
     * Grim's picture of the same movement on one axis: start and target of the interpolation with the fewest and most
     * steps the client can have done. A position packet whose confirmation comes a tick later leaves a range for a while.
     */
    private static final class GrimAxis {
        double startLow, startHigh, goal;
        int low = 3, high = 3;
        double oldLow, oldHigh;
        boolean open;

        double min() {
            return Math.min(at(startLow, low), at(startLow, high));
        }

        double max() {
            return Math.max(at(startHigh, low), at(startHigh, high));
        }

        private double at(double from, int step) {
            return from + (goal - from) / 3 * step;
        }

        double tick(boolean packet, double to, boolean split) {
            open = false;
            if (packet) {
                oldLow = min();
                oldHigh = max();
                startLow = oldLow;
                startHigh = oldHigh;
                goal = to;
                low = high = 0;
                open = split;
            }
            if (!open) low = Math.min(3, low + 1);
            high = Math.min(3, high + 1);
            return open ? (Math.min(oldLow, min()) + Math.max(oldHigh, max())) / 2 : (min() + max()) / 2;
        }
    }

    private interface Aim {
        /** The new yaw, given the bearing now, last tick's, and the yaw before. */
        double next(double bearing, double lastBearing, double yaw);
    }

    private static double quantum(Random r) {
        return Math.pow((0.2 + r.nextDouble() * 0.4) * 0.6 + 0.2, 3) * 8 * 0.15;
    }

    private static Aim bot(Bot bot, Random r) {
        double q = quantum(r);
        double off = (r.nextDouble() - 0.5) * 3;
        return (b, last, y) -> switch (bot) {
            case HARD -> b;
            case ONE_TICK_LATE -> last;
            case OFFSET -> b + off;
            case MOUSE_STEPS -> y + Math.round((b - y) / q) * q;
            case SMOOTH_HALF -> y + Math.round((b - y) * 0.5 / q) * q;
            case SMOOTH_SLOW -> y + (b - y) * 0.2;
            case SPEED_LIMIT -> y + Math.max(-6, Math.min(6, b - y));
            // turned while drawing a frame: the last frame before the tick is up to one frame old
            case PER_FRAME_144 -> b + (last - b) * r.nextDouble() * 0.14;
            case PER_FRAME_60 -> b + (last - b) * r.nextDouble() * 0.33;
            // "legit" setting: goes along with the target and drifts slowly towards it
            case GLIDE -> y + (b - last) + (last - y) * 0.05;
        };
    }

    /** A hand: sees the target late, predicts a little, corrects part of the miss, trembles, turns in mouse steps. */
    private static Aim hand(double skill, Random r) {
        int delay = 2 + r.nextInt(3);
        double gain = 0.15 + r.nextDouble() * 0.25, noise = (0.10 + r.nextDouble() * 0.15) * (1 - skill * 0.5), q = quantum(r);
        double[] seen = new double[8];
        double[] st = new double[3]; // speed estimate, hand speed, ticks
        return (b, last, y) -> {
            int t = (int) st[2]++;
            if (t == 0) java.util.Arrays.fill(seen, b);
            seen[t & 7] = b;
            double old = seen[(t - delay) & 7], older = seen[(t - delay - 1) & 7];
            st[0] += 0.35 * (old - older - st[0]);
            st[1] += 0.6 * (st[0] + gain * (old + st[0] * delay * skill - y) - st[1]);
            double move = st[1] * (1 + noise * r.nextGaussian()) + r.nextGaussian() * 0.05;
            return y + Math.round(move / q) * q;
        };
    }

    private static double unwrap(double b, double near) {
        while (b - near > 180) b -= 360;
        while (b - near < -180) b += 360;
        return b;
    }

    /** Runs fights and returns the tick of the first follow finding, or -1. */
    private static int run(Aim aim, Random r, double distance, boolean shooterMoves, int ticks, boolean live) {
        AimAnalyzer a = new AimAnalyzer();
        Walker target = new Walker(r, 0, distance), me = new Walker(r, 0, 0);
        Seen seen = new Seen();
        seen.x = seen.goalX = target.x;
        seen.z = seen.goalZ = target.z;
        GrimAxis gx = new GrimAxis(), gz = new GrimAxis();
        gx.startLow = gx.startHigh = gx.goal = target.x;
        gz.startLow = gz.startHigh = gz.goal = target.z;
        double yaw = 15, last = 0;
        for (int t = 0; t < ticks; t++) {
            target.tick(r.nextInt(3) == 0 ? 0.28 : 0.216);
            if (shooterMoves) me.tick(0.216);
            seen.tick(t, target);
            double b = unwrap(Math.toDegrees(Math.atan2(me.x - seen.x, seen.z - me.z)), last);
            yaw = aim.next(b, last, yaw);
            last = b;
            double x = seen.x, z = seen.z;
            if (live) {
                // recoil from the server, and one position packet in ten confirmed a tick late
                if (t % 3 == 0) yaw += (r.nextDouble() - 0.5) * 0.3;
                boolean split = r.nextInt(10) == 0;
                x = gx.tick(t % 2 == 0, target.x, split);
                z = gz.tick(t % 2 == 0, target.z, split);
            }
            a.look(me.x, 65.62, me.z, (float) yaw, 5);
            a.target(1, x, 64, z, 1.8, seen.goalX, seen.goalZ);
            if (a.evaluate(AimAnalyzer.Settings.DEFAULT) == AimAnalyzer.Finding.FOLLOW) return t;
        }
        return -1;
    }

    @ParameterizedTest
    @EnumSource(Bot.class)
    void programsAreFound(Bot bot) {
        programs(bot, false);
    }

    @ParameterizedTest
    @EnumSource(Bot.class)
    void programsAreFoundWhileShooting(Bot bot) {
        programs(bot, true);
    }

    private static void programs(Bot bot, boolean live) {
        for (double distance : new double[]{5, 10, 18}) {
            int found = 0, runs = 60;
            long sum = 0;
            for (int i = 0; i < runs; i++) {
                Random r = new Random(i * 31L + bot.ordinal());
                int t = run(bot(bot, r), r, distance, i % 2 == 0, 20 * 45, live);
                if (t >= 0) {
                    found++;
                    sum += t;
                }
            }
            System.out.printf("%s%s %.0f blocks: %d/%d, %.1f s%n", bot, live ? " shooting" : "", distance, found, runs, found == 0 ? 0 : sum / 20.0 / found);
            assertTrue(found >= runs * 0.8, bot + " at " + distance + ": " + found + "/" + runs);
        }
    }

    @ParameterizedTest
    @ValueSource(doubles = {0, 0.5, 1})
    void handsAreNot(double skill) {
        int alerts = 0;
        // 240 players, 5 minutes of nonstop tracking each
        for (int i = 0; i < 240; i++) {
            Random r = new Random(500_000 + i);
            if (run(hand(skill, r), r, 4 + i % 16, i % 2 == 0, 20 * 300, i % 4 < 2) >= 0) alerts++;
        }
        assertEquals(0, alerts);
    }

    /**
     * A gun aimbot as found in the wild: aims ahead of the last position the server sent, by the target's speed (cut
     * when it changes direction) times ping and bullet time, 120 times a second, with the jumps between two solutions
     * eased out and the rest smoothed. Tremble is what a "human" setting would add on top, in degrees.
     */
    private static int runLeading(Random r, double distance, double lead, double smoothMs, double tremble, int ticks) {
        AimAnalyzer a = new AimAnalyzer();
        Walker target = new Walker(r, 0, distance), me = new Walker(r, 0, 0);
        Seen seen = new Seen();
        seen.x = seen.goalX = target.x;
        seen.z = seen.goalZ = target.z;
        boolean moves = r.nextBoolean(), shoots = r.nextBoolean();
        double yaw = 5, shake = 0, goal = Double.NaN, jumpX = 0, jumpZ = 0;
        double aimX = seen.goalX, aimZ = seen.goalZ, speedX = 0, speedZ = 0, dt = 1 / 120.0;
        double knownX = seen.goalX, knownZ = seen.goalZ;
        for (int t = 0; t < ticks; t++) {
            for (int f = 1; f <= 6; f++) {
                double keep = Math.exp(-dt / 0.06);
                jumpX *= keep;
                jumpZ *= keep;
                double x = aimX + speedX * f / 6 + jumpX, z = aimZ + speedZ * f / 6 + jumpZ;
                double next = unwrap(Math.toDegrees(Math.atan2(me.x - x, z - me.z)), yaw);
                if (!Double.isNaN(goal)) yaw += unwrap(next - goal, 0);
                goal = next;
                yaw += (next - yaw) * (smoothMs <= 0 ? 1 : 1 - Math.exp(-dt * 1000 / smoothMs));
            }
            if (shoots && t % 60 < 30) yaw += (r.nextDouble() - 0.5) * 0.35;
            shake = shake * 0.6 + r.nextGaussian() * tremble * 0.8;
            target.tick(r.nextInt(3) == 0 ? 0.28 : 0.216);
            if (moves) me.tick(0.216);
            double oldX = seen.goalX, oldZ = seen.goalZ;
            seen.tick(t, target);
            // one position in twenty reaches Grim a tick late
            if (t % 2 != 0 || r.nextInt(20) != 0) {
                knownX = seen.goalX;
                knownZ = seen.goalZ;
            }
            a.look(me.x, 65.62, me.z, (float) (yaw + shake), 5);
            a.target(1, seen.x, 64, seen.z, 1.8, knownX, knownZ);
            if (a.evaluate(AimAnalyzer.Settings.DEFAULT) == AimAnalyzer.Finding.FOLLOW) return t;

            double fromX = aimX + speedX, fromZ = aimZ + speedZ;
            if (t % 2 == 0) {
                double vx = (seen.goalX - oldX) / 2, vz = (seen.goalZ - oldZ) / 2;
                double cut = vx * speedX + vz * speedZ < 0 ? 0.25 : 1;
                speedX = vx * cut;
                speedZ = vz * cut;
            }
            aimX = seen.goalX + speedX * lead;
            aimZ = seen.goalZ + speedZ * lead;
            jumpX += fromX - aimX;
            jumpZ += fromZ - aimZ;
        }
        return -1;
    }

    @ParameterizedTest
    @CsvSource({"1, 60, 0, 54", "2.5, 60, 0, 54", "4, 60, 0, 48", "2.5, 0, 0, 54", "2.5, 200, 0, 54", "2.5, 60, 0.05, 30"})
    void leadingProgramsAreFound(double lead, double smoothMs, double tremble, int least) {
        int found = 0;
        long sum = 0;
        for (int i = 0; i < 60; i++) {
            int t = runLeading(new Random(77 + i * 31L), new double[]{8, 20, 45}[i % 3], lead, smoothMs, tremble, 20 * 45);
            if (t >= 0) {
                found++;
                sum += t;
            }
        }
        System.out.printf("leading %.1f ticks, smooth %.0f ms, tremble %.2f: %d/60, %.1f s%n", lead, smoothMs, tremble, found, found == 0 ? 0 : sum / 20.0 / found);
        assertTrue(found >= least, found + "/60");
    }

    private static int snaps(int turnTicks, boolean back) {
        AimAnalyzer a = new AimAnalyzer();
        int found = 0;
        for (int n = 0; n < 6; n++) {
            float from = 60 + n * 5;
            for (int t = 0; t < 20; t++) {
                float yaw = t < 10 ? from : t - 9 >= turnTicks ? (back && t - 9 > turnTicks ? from : 0) : from * (1 - (t - 9f) / turnTicks);
                a.look(0, 65.62, 0, yaw, 2);
                a.target(1, 0, 64, 12, 1.8, 0, 12);
                if (a.evaluate(AimAnalyzer.Settings.DEFAULT) == AimAnalyzer.Finding.SNAP) found++;
            }
        }
        return found;
    }

    @Test
    void oneTickSnapsAreFound() {
        assertTrue(snaps(1, false) > 0, "stays on the target");
        assertTrue(snaps(1, true) > 0, "turns straight back (silent aim)");
    }

    @Test
    void flicksOfAHandAreNot() {
        assertEquals(0, snaps(2, false));
        assertEquals(0, snaps(4, false));
    }
}
