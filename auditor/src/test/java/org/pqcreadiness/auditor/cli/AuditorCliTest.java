package org.pqcreadiness.auditor.cli;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditorCliTest {

    @TempDir
    Path root;

    @Test
    void printsSkippedFilePathAndReasonToStandardError() throws Exception {
        Path src = Files.createDirectories(root.resolve("src/main/java/demo"));

        Files.writeString(src.resolve("Good.java"), """
                package demo;
                import java.security.KeyPairGenerator;
                class Good {
                    void generate() throws Exception {
                        KeyPairGenerator.getInstance("RSA");
                    }
                }
                """);

        Files.writeString(src.resolve("Broken.java"), """
                package demo;
                class Broken {
                    void incomplete() {
                """);

        ByteArrayOutputStream capturedError = new ByteArrayOutputStream();
        PrintStream originalError = System.err;

        try (PrintStream redirectedError =
                     new PrintStream(capturedError, true, StandardCharsets.UTF_8)) {
            System.setErr(redirectedError);
            AuditorCli.main(new String[]{
                    root.toString(),
                    "--out", root.resolve("audit-out").toString(),
                    "--name", "fixture"
            });
        } finally {
            System.setErr(originalError);
        }

        String errorOutput = capturedError.toString(StandardCharsets.UTF_8);
        assertTrue(errorOutput.contains(
                "Skipped source file src/main/java/demo/Broken.java:"));
    }

    @Test
    void completesWhenASourceDirectoryIsUnreadable() throws Exception {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permission bits are required");

        Path src = Files.createDirectories(root.resolve("src/main/java/demo"));
        Files.writeString(src.resolve("Good.java"), """
                package demo;
                import java.security.KeyPairGenerator;
                class Good {
                    void generate() throws Exception {
                        KeyPairGenerator.getInstance("RSA");
                    }
                }
                """);
        Path locked = Files.createDirectory(src.resolve("locked"));
        Files.writeString(locked.resolve("Hidden.java"), "package demo.locked; class Hidden {}");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));

        ByteArrayOutputStream capturedError = new ByteArrayOutputStream();
        PrintStream originalError = System.err;

        try {
            // the superuser can read any directory regardless of its mode bits
            Assumptions.assumeFalse(Files.isReadable(locked), "directory is still readable (running as root?)");

            try (PrintStream redirectedError =
                         new PrintStream(capturedError, true, StandardCharsets.UTF_8)) {
                System.setErr(redirectedError);
                AuditorCli.main(new String[]{
                        root.toString(),
                        "--out", root.resolve("audit-out").toString(),
                        "--name", "fixture"
                });
            } finally {
                System.setErr(originalError);
            }

            String errorOutput = capturedError.toString(StandardCharsets.UTF_8);
            assertTrue(errorOutput.contains(
                    "Skipped source file src/main/java/demo/locked: Directory could not be read"));
            assertTrue(Files.isRegularFile(root.resolve("audit-out/readiness-report.json")));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }
}