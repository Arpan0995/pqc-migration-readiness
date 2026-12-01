package org.pqcreadiness.auditor.score;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModuleResolverTest {

    @TempDir
    Path root;

    @Test
    void unreadableDirectoryDoesNotStopModuleDiscovery() throws IOException {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "POSIX permission bits are required");

        Files.createDirectories(root.resolve("core/src"));
        Files.writeString(root.resolve("core/pom.xml"), "<project/>");
        Path locked = Files.createDirectory(root.resolve("locked"));
        Files.writeString(locked.resolve("pom.xml"), "<project/>");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));

        try {
            // the superuser can read any directory regardless of its mode bits
            Assumptions.assumeFalse(Files.isReadable(locked), "directory is still readable (running as root?)");

            ModuleResolver resolver = new ModuleResolver(root);

            assertEquals("core", resolver.resolve("core/src/A.java"));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
