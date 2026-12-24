package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs {@code container-bootstrap.sh} in a local shell, without a Kubernetes cluster.
 */
@DisabledOnOs(OS.WINDOWS)
class ContainerBootstrapScriptTest {

    @TempDir
    private Path work;

    @Test
    void failingCommandDoesNotEndLoop() throws Exception {
        var failing = command("1", "echo failing; exit 3");
        var succeeding = command("2", "echo succeeding");
        var bootstrap = work.resolve("bootstrap.sh");
        try (var is = ContainerListenDecorator.class.getResourceAsStream("scripts/container-bootstrap.sh")) {
            Files.copy(is, bootstrap);
        }
        var builder = new ProcessBuilder("sh", bootstrap.toString())
                .redirectErrorStream(true)
                .redirectOutput(work.resolve("log.txt").toFile());
        builder.environment().put("JENKINS_CONTAINER_WORK", work.toString());
        builder.environment().put("JENKINS_CONTAINER_NAME", "main");
        var process = builder.start();
        try {
            await().atMost(Duration.ofSeconds(30))
                    .until(() -> !process.isAlive() || Files.exists(succeeding.resolve("status.txt")));
            assertTrue(process.isAlive(), "the loop should still be waiting for commands");
            assertEquals("3", Files.readString(failing.resolve("status.txt")).trim());
            assertEquals("failing", Files.readString(failing.resolve("out.txt")).trim());
            assertEquals("0", Files.readString(succeeding.resolve("status.txt")).trim());
            assertEquals(
                    "succeeding",
                    Files.readString(succeeding.resolve("out.txt")).trim());
        } finally {
            process.destroyForcibly().waitFor();
        }
    }

    private Path command(String name, String script) throws IOException {
        var procDir = Files.createDirectories(work.resolve("main").resolve(name));
        Files.writeString(procDir.resolve("shell.txt"), "sh");
        Files.writeString(procDir.resolve("script.sh"), script);
        return procDir;
    }
}
