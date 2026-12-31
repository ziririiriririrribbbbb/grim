package ac.grim.grimac.utils.cityrp;

import org.junit.jupiter.api.Test;

import static ac.grim.grimac.utils.cityrp.ClientMarks.Mark.INPUT;
import static ac.grim.grimac.utils.cityrp.ClientMarks.Mark.PING;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientMarksTest {

    private static int pings(int gap, int ticks) {
        ClientMarks m = new ClientMarks();
        int found = 0;
        for (int t = 0; t < ticks; t++) {
            if (t % gap == 0 && m.ping() == PING) found++;
            m.tickEnd();
        }
        return found;
    }

    @Test
    void slowPingsAreReportedOnce() {
        assertEquals(1, pings(20, 2000));
        assertEquals(0, pings(20, 200), "too few");
        assertEquals(0, pings(1, 2000), "F3 network chart");
    }

    @Test
    void repeatedInputIsReportedOnce() {
        ClientMarks m = new ClientMarks();
        int found = 0;
        for (int shot = 0; shot < 20; shot++) {
            for (int t = 0; t < 10; t++) m.tickEnd();
            if (m.input(32) == INPUT) found++;
        }
        assertEquals(1, found);
    }

    @Test
    void changingAndEmptyInputIsNot() {
        ClientMarks m = new ClientMarks();
        for (int i = 0; i < 100; i++) {
            m.tickEnd();
            assertEquals(ClientMarks.Mark.NONE, m.input(i % 2 == 0 ? 32 : 33));
        }
        for (int i = 0; i < 100; i++) assertEquals(ClientMarks.Mark.NONE, m.input(0));
    }
}
