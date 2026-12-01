package org.pqcreadiness.auditor.scan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.pqcreadiness.auditor.model.Category;
import org.pqcreadiness.auditor.model.Finding;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wave-2 detection tests: extended JCA entry points (Signature, KeyAgreement,
 * KeyFactory, KEM) and concrete key-type coupling (F4). See
 * {@code docs/research/02-detection-rule-catalog.md} &sect;3&ndash;4.
 */
class Wave2DetectionTest {

    @TempDir
    Path dir;

    private List<Finding> scanClass(String className, String source) throws IOException {
        Files.writeString(dir.resolve(className + ".java"), source);
        return new Scanner().scan(dir).findings();
    }

    @Test
    void flagsEcdsaSignature() throws IOException {
        List<Finding> f = scanClass("S1", """
                package fixture;
                import java.security.Signature;
                class S1 { void m() throws Exception { Signature.getInstance("SHA256withECDSA"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-SIG-ECDSA", f.get(0).ruleId());
        assertEquals(Category.SIGNATURE, f.get(0).category());
    }

    @Test
    void flagsRsaPssSignature() throws IOException {
        List<Finding> f = scanClass("S2", """
                package fixture;
                import java.security.Signature;
                class S2 { void m() throws Exception { Signature.getInstance("RSASSA-PSS"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-SIG-RSA", f.get(0).ruleId());
    }

    @Test
    void flagsEd25519Signature() throws IOException {
        List<Finding> f = scanClass("S3", """
                package fixture;
                import java.security.Signature;
                class S3 { void m() throws Exception { Signature.getInstance("Ed25519"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-SIG-ED25519", f.get(0).ruleId());
    }

    @Test
    void flagsEd448Signature() throws IOException {
        List<Finding> f = scanClass("Ed448Signature", """
            package fixture;
            import java.security.Signature;
            class Ed448Signature {
                void m() throws Exception {
                    Signature.getInstance("Ed448");
                }
            }
            """);

        assertEquals(1, f.size());
        assertEquals("JCA-SIG-ED448", f.get(0).ruleId());
        assertEquals(Category.SIGNATURE, f.get(0).category());
    }

    @Test
    void flagsEdDsaSignature() throws IOException {
        List<Finding> f = scanClass("EdDsaSignature", """
            package fixture;
            import java.security.Signature;
            class EdDsaSignature {
                void m() throws Exception {
                    Signature.getInstance("EdDSA");
                }
            }
            """);

        assertEquals(1, f.size());
        assertEquals("JCA-SIG-EDDSA", f.get(0).ruleId());
        assertEquals(Category.SIGNATURE, f.get(0).category());
    }

    @Test
    void flagsKeyAgreement() throws IOException {
        List<Finding> f = scanClass("KA", """
                package fixture;
                import javax.crypto.KeyAgreement;
                class KA { void m() throws Exception { KeyAgreement.getInstance("ECDH"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-KA-ECDH", f.get(0).ruleId());
        assertEquals(Category.KEY_ESTABLISHMENT, f.get(0).category());
    }

    @Test
    void flagsDhKem() throws IOException {
        List<Finding> f = scanClass("K1", """
                package fixture;
                import javax.crypto.KEM;
                class K1 { void m() throws Exception { KEM.getInstance("DHKEM"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-KEM-DHKEM", f.get(0).ruleId());
        assertEquals(Category.KEY_ESTABLISHMENT, f.get(0).category());
    }

    @Test
    void flagsDhKemWithProviderAndQualifiedReceiver() throws IOException {
        List<Finding> f = scanClass("K2", """
                package fixture;
                class K2 { void m() throws Exception { javax.crypto.KEM.getInstance("dhkem", "SunJCE"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-KEM-DHKEM", f.get(0).ruleId());
        assertEquals(Category.KEY_ESTABLISHMENT, f.get(0).category());
    }

    @Test
    void doesNotFlagMlKem() throws IOException {
        List<Finding> f = scanClass("K3", """
                package fixture;
                import javax.crypto.KEM;
                class K3 { void m() throws Exception {
                    KEM.getInstance("ML-KEM-768");
                    KEM.getInstance("ML-KEM");
                } }
                """);
        assertTrue(f.isEmpty());
    }

    @Test
    void flagsKeyFactory() throws IOException {
        List<Finding> f = scanClass("KF", """
                package fixture;
                import java.security.KeyFactory;
                class KF { void m() throws Exception { KeyFactory.getInstance("RSA"); } }
                """);
        assertEquals(1, f.size());
        assertEquals("JCA-KF-RSA", f.get(0).ruleId());
    }

    @Test
    void flagsConcreteKeyTypeCoupling() throws IOException {
        List<Finding> f = scanClass("TC", """
                package fixture;
                import java.security.interfaces.RSAPublicKey;
                class TC {
                    RSAPublicKey field;
                    RSAPublicKey use(RSAPublicKey in) { return in; }
                }
                """);
        // field type + parameter type + return type = 3 occurrences
        assertEquals(3, f.size());
        assertTrue(f.stream().allMatch(x -> x.ruleId().equals("FRAG-F4-RSAPublicKey")));
        assertTrue(f.stream().allMatch(x -> x.fragility().contains("F4")));
        assertTrue(f.stream().allMatch(x -> x.category() == Category.TYPE_COUPLING));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "plain instanceof | k instanceof RSAPublicKey | RSAPublicKey",
            "type-test pattern | k instanceof RSAPublicKey r | RSAPublicKey",
            "final type-test pattern | k instanceof final ECPrivateKey e | ECPrivateKey",
            "switch pattern | switch (k) { case RSAPublicKey r -> true; default -> false; } | RSAPublicKey",
            "record pattern | k instanceof Holder(RSAPublicKey r) | RSAPublicKey"
    })
    void reportsConcreteKeyTypeOncePerPatternSite(String scenario, String expression, String keyType) throws IOException {
        List<Finding> f = scanClass("KeyPattern", """
                package fixture;
                import java.security.interfaces.RSAPublicKey;
                import java.security.interfaces.ECPrivateKey;
                class KeyPattern {
                    record Holder(Object key) {}
                    boolean test(Object k) { return %s; }
                }
                """.formatted(expression));
        assertEquals(1, f.size(), scenario);
        assertEquals("FRAG-F4-" + keyType, f.get(0).ruleId());
    }

    @Test
    void visitsTheTestedExpressionOfAnInstanceofPattern() throws IOException {
        List<Finding> f = scanClass("KeyExpression", """
                package fixture;
                import java.security.KeyFactory;
                import java.security.interfaces.RSAPublicKey;
                class KeyExpression {
                    boolean test() throws Exception {
                        return KeyFactory.getInstance("RSA").generatePublic(null) instanceof RSAPublicKey r;
                    }
                }
                """);
        assertEquals(2, f.size());
        assertEquals(1, f.stream().filter(x -> x.ruleId().equals("JCA-KF-RSA")).count());
        assertEquals(1, f.stream().filter(x -> x.ruleId().equals("FRAG-F4-RSAPublicKey")).count());
    }

    @Test
    void flagsAdditionalConcreteKeyTypeCoupling() throws IOException {
        List<Finding> f = scanClass("TC2", """
                package fixture;
                import java.security.interfaces.EdECKey;
                import java.security.interfaces.XECKey;
                import java.security.interfaces.RSAMultiPrimePrivateCrtKey;
                class TC2 {
                    EdECKey edField;
                    XECKey xecField;
                    RSAMultiPrimePrivateCrtKey rsaField;
                }
                """);
        assertEquals(3, f.size());
        assertTrue(f.stream().anyMatch(x -> x.ruleId().equals("FRAG-F4-EdECKey")));
        assertTrue(f.stream().anyMatch(x -> x.ruleId().equals("FRAG-F4-XECKey")));
        assertTrue(f.stream().anyMatch(x -> x.ruleId().equals("FRAG-F4-RSAMultiPrimePrivateCrtKey")));
        assertTrue(f.stream().allMatch(x -> x.fragility().contains("F4")));
        assertTrue(f.stream().allMatch(x -> x.category() == Category.TYPE_COUPLING));
    }

    @Test
    void doesNotFlagMacOrDigest() throws IOException {
        List<Finding> f = scanClass("N", """
                package fixture;
                import javax.crypto.Mac;
                import java.security.MessageDigest;
                class N { void m() throws Exception {
                    Mac.getInstance("HmacSHA256");
                    MessageDigest.getInstance("SHA-256");
                } }
                """);
        assertTrue(f.isEmpty());
    }

    @Test
    void doesNotFlagSymmetricSignatureLikeName() throws IOException {
        // HmacSHA256 is not a Signature algorithm; ensure signatureFamily rejects it.
        List<Finding> f = scanClass("N2", """
                package fixture;
                import java.security.Signature;
                class N2 { void m() throws Exception { Signature.getInstance("SHA256withXYZ"); } }
                """);
        assertTrue(f.isEmpty());
    }

    @Test
    void flagsElGamalCipher() throws IOException {
        List<Finding> findings = scanClass("ElGamalCipher", """
                package fixture;
                import javax.crypto.Cipher;
                class ElGamalCipher {
                    void encrypt() throws Exception {
                        Cipher.getInstance("ElGamal/None/NoPadding");
                    }
                }
                """);

        assertEquals(1, findings.size());
        assertEquals("JCA-CIPHER-ELGAMAL", findings.get(0).ruleId());
    }
}
