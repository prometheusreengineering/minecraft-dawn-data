package ing.prometheusreengineer.minecraft.dawn.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PkiTest {
    @TempDir
    Path dir;

    @Test
    void issuesTheHostsCertificateFromAFreshCa() throws Exception {
        Pki pki = Pki.generate(List.of("api.dawn.gg", "misc-api.dawn.gg"));
        X509Certificate ca = pki.ca();
        X509Certificate leaf = pki.leaf();
        leaf.verify(ca.getPublicKey());
        assertEquals(0, ca.getBasicConstraints());
        assertEquals(-1, leaf.getBasicConstraints());
        assertEquals(List.of("api.dawn.gg", "misc-api.dawn.gg"),
                leaf.getSubjectAlternativeNames().stream().map(name -> (String) name.get(1)).toList());
        assertTrue(leaf.getNotAfter().getTime() - System.currentTimeMillis() <= Pki.VALIDITY.toMillis());

        Path pem = dir.resolve("ca/ca.pem");
        pki.writeCa(pem);
        String text = Files.readString(pem);
        assertFalse(text.contains("PRIVATE"));
        try (var in = Files.newInputStream(pem)) {
            assertEquals(ca, CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
    }

    @Test
    void eachRunHasItsOwnCa() throws Exception {
        List<String> hosts = List.of("api.dawn.gg");
        assertFalse(Pki.generate(hosts).ca().equals(Pki.generate(hosts).ca()));
    }
}
