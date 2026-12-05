package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ReplayHostsTest {
    @Test
    void matchesListedHostsOnly() {
        ReplayHosts replay = ReplayHosts.parse(" api.dawn.gg , misc-api.dawn.gg,", "127.0.0.1");
        assertEquals(Set.of("api.dawn.gg", "misc-api.dawn.gg"), replay.hosts());
        assertTrue(replay.matches("api.dawn.gg"));
        assertTrue(replay.matches("API.Dawn.GG."));
        assertFalse(replay.matches("cdn.dawn.gg"));
        assertFalse(replay.matches("dawn.gg"));
    }

    @Test
    void emptyMatchesNothing() {
        ReplayHosts replay = ReplayHosts.parse("", "127.0.0.1");
        assertTrue(replay.hosts().isEmpty());
        assertFalse(replay.matches(""));
    }

    @Test
    void addressIsALiteral() {
        assertArrayEquals(new byte[] {127, 0, 47, 1}, ReplayHosts.parse("a", "127.0.47.1").address().getAddress());
        assertEquals(16, ReplayHosts.parse("a", "::1").address().getAddress().length);
        assertThrows(IllegalArgumentException.class, () -> ReplayHosts.parse("a", "localhost"));
    }
}
