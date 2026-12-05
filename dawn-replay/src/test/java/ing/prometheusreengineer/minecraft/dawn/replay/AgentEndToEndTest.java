package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ing.prometheusreengineer.minecraft.dawn.replay.agent.ReplayAgent;
import ing.prometheusreengineer.minecraft.dawn.replay.agent.ReplayHosts;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole redirect: a JVM with the packaged agent reaches "api.dawn.gg" by name, Dawn's way, and lands on the
 * recorder, which trusts nothing but the CA it wrote. Needs replay-agent's jar, so it runs in a Maven build of the whole
 * repo and is skipped where the agent is only a classes folder (an IDE).
 */
class AgentEndToEndTest {
    @TempDir
    Path dir;

    @Test
    void gameWithTheAgentReachesTheRecorderByName() throws Exception {
        Path agent = Path.of(ReplayAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assumeTrue(agent.toString().endsWith(".jar"), "replay-agent isn't packaged: " + agent);

        try (Recorder recorder = new Recorder(dir)) {
            Path ca = dir.resolve("ca.pem");
            recorder.pki.writeCa(ca);
            Process probe = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-javaagent:" + agent,
                            "-D" + ReplayHosts.HOSTS + "=" + DawnLikeClient.HOST,
                            "-D" + ReplayAgent.CA + "=" + ca,
                            "-cp",
                            System.getProperty("java.class.path"),
                            AgentProbe.class.getName(),
                            String.valueOf(recorder.port()))
                    .redirectErrorStream(true)
                    .start();
            String output = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(probe.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, probe.exitValue(), output);
            assertTrue(output.contains("REST 200 {\"user\""), output);
            assertTrue(output.contains("WS {\"type\":\"hello\""), output);

            recorder.await(Recorder.type("ws-close"));
            assertEquals(List.of("recording", "http", "ws-open", "ws", "ws-close"),
                    recorder.lines().stream().map(line -> line.get("type").getAsString()).toList());
        }
    }
}
