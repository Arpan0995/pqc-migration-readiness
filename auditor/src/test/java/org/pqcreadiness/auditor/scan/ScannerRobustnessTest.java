package org.pqcreadiness.auditor.scan;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.pqcreadiness.auditor.model.SkippedFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AccessDeniedException;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ScannerRobustnessTest {

    @TempDir
    Path root;

    @Test
    void skipsUndecodableSourceAndContinuesScanning() throws IOException {
        Path good = root.resolve("Good.java");
        Files.writeString(good, """
                import java.security.KeyPairGenerator;
                class Good {
                    void generate() throws Exception {
                        KeyPairGenerator.getInstance("RSA");
                    }
                }
                """);

        Path bad = root.resolve("Bad.java");
        byte[] invalidUtf8 = "class Bad { String value = \"".getBytes(StandardCharsets.UTF_8);
        byte[] suffix = "\"; }".getBytes(StandardCharsets.UTF_8);
        byte[] source = new byte[invalidUtf8.length + 1 + suffix.length];
        System.arraycopy(invalidUtf8, 0, source, 0, invalidUtf8.length);
        source[invalidUtf8.length] = (byte) 0xff;
        System.arraycopy(suffix, 0, source, invalidUtf8.length + 1, suffix.length);
        Files.write(bad, source);

        ScanResult result = new Scanner().scan(root);

        assertEquals(1, result.findings().size());
        assertTrue(result.fileLineCounts().containsKey("Good.java"));
        assertEquals(1, result.skippedFiles().size());
        assertEquals("Bad.java", result.skippedFiles().get(0).path());
        assertFalse(result.skippedFiles().get(0).reason().isBlank());
        assertFalse(result.fileLineCounts().containsKey("Bad.java"));
    }

    @Test
    void skipsUnreadableDirectoryAndContinuesScanning() throws IOException {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permission bits are required");

        Path ok = Files.createDirectory(root.resolve("ok"));
        Files.writeString(ok.resolve("G.java"), """
                import java.security.KeyPairGenerator;
                class G {
                    void generate() throws Exception {
                        KeyPairGenerator.getInstance("RSA");
                    }
                }
                """);
        Path locked = Files.createDirectory(root.resolve("locked"));
        Files.writeString(locked.resolve("Hidden.java"), "class Hidden {}");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));

        try {
            // the superuser can read any directory regardless of its mode bits
            Assumptions.assumeFalse(Files.isReadable(locked), "directory is still readable (running as root?)");

            ScanResult result = new Scanner().scan(root);

            assertEquals(1, result.findings().size());
            assertTrue(result.fileLineCounts().containsKey("ok/G.java"));
            assertEquals(1, result.skippedFiles().size());
            assertEquals("locked", result.skippedFiles().get(0).path());
            assertTrue(result.skippedFiles().get(0).reason().startsWith("Directory could not be read"));
            assertTrue(result.skippedFiles().get(0).reason().contains("AccessDeniedException"));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void reportsUnreadableDirectoriesInPathOrder() throws IOException {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permission bits are required");

        List<Path> locked = new ArrayList<>();
        for (String name : List.of("zeta", "alpha", "mid")) {
            Path dir = Files.createDirectory(root.resolve(name));
            Files.writeString(dir.resolve("Hidden.java"), "class Hidden {}");
            locked.add(dir);
        }
        for (Path dir : locked) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
        }

        try {
            Assumptions.assumeFalse(Files.isReadable(locked.get(0)), "directory is still readable (running as root?)");

            ScanResult result = new Scanner().scan(root);

            assertEquals(List.of("alpha", "mid", "zeta"),
                    result.skippedFiles().stream().map(SkippedFile::path).toList());
        } finally {
            for (Path dir : locked) {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
        }
    }

    @Test
    void doesNotReportUnreadableDirectoriesTheScanExcludes() throws IOException {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permission bits are required");

        Path target = Files.createDirectory(root.resolve("target"));
        Path testRoot = Files.createDirectories(root.resolve("src/test/java"));
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("---------"));
        Files.setPosixFilePermissions(testRoot, PosixFilePermissions.fromString("---------"));

        try {
            Assumptions.assumeFalse(Files.isReadable(target), "directory is still readable (running as root?)");

            ScanResult result = new Scanner(Set.of("target"), true).scan(root);

            assertTrue(result.skippedFiles().isEmpty());
        } finally {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(testRoot, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void keepsTheDeprecatedUnparseableFilesAccessor() throws IOException {
        Files.writeString(root.resolve("Broken.java"), "class Broken {");

        ScanResult result = new Scanner().scan(root);

        assertEquals(java.util.List.of(Path.of("Broken.java")), result.unparseableFiles());
    }

    @Test
    void checkVersion() throws IOException {
        Files.writeString(root.resolve("Good.java"), """
                import module java.base;
                class Good {
                    void generate(){
                        try { KeyPairGenerator.getInstance("RSA"); } catch (NoSuchAlgorithmException _) {}
                    }
                }
                """);
        ScanResult result = new Scanner().scan(root);


        assertEquals(1, result.findings().size());
        assertEquals("JCA-KPG-RSA", result.findings().get(0).ruleId());
        assertEquals(0, result.skippedFiles().size());
    }

    @Test
    void statementbeforesuperparsesandyieldsitsfinding() throws IOException {
        Files.writeString(root.resolve("Good.java"), """
                import module java.base;
                
                class Good {
                    Good() throws NoSuchAlgorithmException {
                        KeyPairGenerator.getInstance("RSA");
                        super();
                    }
                }
                """);
        ScanResult result = new Scanner().scan(root);


        assertEquals(1, result.findings().size());
        assertEquals("JCA-KPG-RSA", result.findings().get(0).ruleId());
        assertEquals(0, result.skippedFiles().size());
    }

    @Test
    void fileSystemExceptionReasonDoesNotExposeAbsolutePath() {
        String absolutePath = root.resolve("Bad.java").toAbsolutePath().toString();
        AccessDeniedException exception = new AccessDeniedException(absolutePath, null, "Access denied");

        String reason = Scanner.exceptionReason(exception, "Bad.java");

        assertEquals("AccessDeniedException: Access denied", reason);
        assertFalse(reason.contains(absolutePath));
    }
}
