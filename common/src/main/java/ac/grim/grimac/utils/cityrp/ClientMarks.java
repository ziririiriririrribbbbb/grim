package ac.grim.grimac.utils.cityrp;

/**
 * Packets that a gun cheat sends and the vanilla client does not. One instance per player, fed from the netty thread;
 * time is counted in client ticks, so lag does not matter.
 * <ul>
 *     <li>Ping: vanilla asks for a ping every tick, and only while the F3 network chart is open. A cheat that leads its
 *     target by the ping asks about once a second. Another mod could do that too, so this alone proves nothing.</li>
 *     <li>Input: vanilla sends the pressed keys only when they changed. A cheat that fakes "sneaking, nothing else"
 *     before each shot repeats the same packet.</li>
 * </ul>
 * Each mark is reported once per session.
 */
public final class ClientMarks {

    public enum Mark { NONE, PING, INPUT }

    private static final int PINGS = 15, MIN_GAP = 10, MAX_GAP = 60;
    private static final int REPEATS = 4, REPEAT_WINDOW = 1200;

    private int tick;
    private int lastPing = -1, pings;
    private int lastInput = -1, repeats, firstRepeat;

    public void tickEnd() {
        tick++;
    }

    public Mark ping() {
        int gap = tick - lastPing;
        boolean spaced = lastPing >= 0 && gap >= MIN_GAP && gap <= MAX_GAP;
        lastPing = tick;
        if (pings >= PINGS) return Mark.NONE; // reported already
        pings = spaced ? pings + 1 : 0;
        return pings == PINGS ? Mark.PING : Mark.NONE;
    }

    /** @param keys the pressed keys, one bit each */
    public Mark input(int keys) {
        boolean same = keys == lastInput;
        lastInput = keys;
        // no keys at all is what a new player object starts with (respawn, world change)
        if (!same || keys == 0 || repeats >= REPEATS) return Mark.NONE;
        if (repeats == 0 || tick - firstRepeat > REPEAT_WINDOW) {
            repeats = 0;
            firstRepeat = tick;
        }
        return ++repeats == REPEATS ? Mark.INPUT : Mark.NONE;
    }
}
