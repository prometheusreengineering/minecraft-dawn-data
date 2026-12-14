package ing.prometheusreengineer.minecraft.dawn.replay.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The agent in a JVM of each Java a Dawn target runs on, since the resolver differs by version (8, 9 to 17, 18 on): the
 * build's own, and each Java home listed in {@code REPLAY_JVMS} (separated by the path separator; CI lists 8 and 17).
 * A probe compiled for Java 8 checks that the replay's host resolves to the replay under its own name, that other
 * names still go to the JDK, and that the default trust store holds the replay's CA.
 */
class AgentJvmTest {
    private static final String PROBE = String.join("\n",
            "import java.net.*;",
            "import java.security.cert.X509Certificate;",
            "import javax.net.ssl.*;",
            "public class Probe {",
            "  public static void main(String[] args) throws Exception {",
            "    InetAddress replay = InetAddress.getByName(\"api.dawn.gg\");",
            "    System.out.println(\"replay \" + replay.getHostName() + \"/\" + replay.getHostAddress());",
            "    System.out.println(\"localhost \" + InetAddress.getByName(\"localhost\").isLoopbackAddress());",
            "    try {",
            "      InetAddress.getByName(\"nothing.invalid\");",
            "      System.out.println(\"invalid resolved\");",
            "    } catch (UnknownHostException e) {",
            "      System.out.println(\"invalid unknown\");",
            "    }",
            "    TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());",
            "    factory.init((java.security.KeyStore) null);",
            "    for (X509Certificate ca : ((X509TrustManager) factory.getTrustManagers()[0]).getAcceptedIssuers()) {",
            "      if (ca.getSubjectX500Principal().getName().equals(\"CN=Replay Test CA\")) {",
            "        System.out.println(\"trusted\");",
            "      }",
            "    }",
            "  }",
            "}",
            "");

    @TempDir
    static Path dir;

    @TestFactory
    Stream<DynamicTest> agentRedirectsAndTrustsOnEveryJava() throws Exception {
        Path agent = agentJar();
        Path probe = compileProbe();
        Path ca = TrustStoresTest.selfSignedCa(dir, "CN=Replay Test CA");
        List<String> homes = new ArrayList<>();
        homes.add(System.getProperty("java.home"));
        String listed = System.getenv("REPLAY_JVMS");
        if (listed != null) {
            for (String home : listed.split(File.pathSeparator)) {
                if (!home.trim().isEmpty()) {
                    homes.add(home.trim());
                }
            }
        }
        return homes.stream().map(home -> DynamicTest.dynamicTest(home, () -> {
            Process process = new ProcessBuilder(
                            Path.of(home, "bin", "java").toString(),
                            "-javaagent:" + agent,
                            "-D" + ReplayHosts.HOSTS + "=api.dawn.gg",
                            "-D" + ReplayAgent.CA + "=" + ca,
                            "-cp", probe.toString(),
                            "Probe")
                    .redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), output);
            assertEquals(0, process.exitValue(), output);
            assertTrue(output.contains("replay api.dawn.gg/127.0.0.1"), output);
            assertTrue(output.contains("localhost true"), output);
            assertTrue(output.contains("invalid unknown"), output);
            assertTrue(output.contains("trusted"), output);
        }));
    }

    /** The agent as the game gets it: a jar with Premain-Class and the resolver's service file. */
    private static Path agentJar() throws Exception {
        Path classes = Path.of(ReplayAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", ReplayAgent.class.getName());
        Path jar = dir.resolve("replay-agent.jar");
        try (OutputStream out = Files.newOutputStream(jar);
                JarOutputStream zip = new JarOutputStream(out, manifest);
                Stream<Path> files = Files.walk(classes)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                zip.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(file));
                zip.closeEntry();
            }
        }
        return jar;
    }

    private static Path compileProbe() throws IOException {
        Path source = dir.resolve("probe/Probe.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, PROBE);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        int status = javac.run(null, null, null, "--release", "8", "-Xlint:-options", source.toString());
        assertEquals(0, status, "the probe didn't compile");
        return source.getParent();
    }
}
