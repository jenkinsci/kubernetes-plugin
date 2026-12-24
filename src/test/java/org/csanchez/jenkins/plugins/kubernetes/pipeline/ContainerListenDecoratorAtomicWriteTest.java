package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.remoting.Callable;
import hudson.remoting.Future;
import hudson.remoting.VirtualChannel;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesSlave;
import org.csanchez.jenkins.plugins.kubernetes.PodTemplateBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests of {@link ContainerListenDecorator} which do not need a Kubernetes cluster.
 */
@DisabledOnOs(OS.WINDOWS)
class ContainerListenDecoratorAtomicWriteTest {

    /** Names of files which a container polls for and uses as soon as they exist. */
    private static final Set<String> POLLED = Set.of("bootstrap.sh", "script.sh");

    @TempDir
    private Path workspace;

    @Test
    void polledFilesAppearComplete() throws Exception {
        var channel = new LocalChannel();
        launch(channel);
        assertEquals(POLLED, channel.polledFileNames());
        channel.assertPolledFilesUnchanged();
    }

    @Test
    void bootstrapCreatedByParallelBranch() throws Exception {
        var channel = new LocalChannel();
        // The other branch runs from start to finish while this one is still writing its copy of the script.
        channel.onBootstrapStarted = () -> launch(channel);
        launch(channel);
        assertEquals(3, channel.polled.size(), "one bootstrap.sh and two script.sh: " + channel.polled.keySet());
        channel.assertPolledFilesUnchanged();
        try (var files = Files.list(workspace.resolve("container-work"))) {
            assertEquals(
                    List.of("bootstrap.sh", "main"),
                    files.map(f -> f.getFileName().toString()).sorted().toList());
        }
    }

    private void launch(VirtualChannel channel) throws IOException {
        var node = mock(KubernetesSlave.class);
        when(node.getPod()).thenReturn(Optional.of(pod()));
        when(node.getPodName()).thenReturn("pod");
        new ContainerListenDecorator("main", null, null)
                .decorate(new Launcher.LocalLauncher(TaskListener.NULL, channel), node)
                .launch()
                .cmds("echo", "hello")
                .quiet(true)
                .start();
    }

    private Pod pod() {
        return new PodBuilder()
                .withNewSpec()
                .addNewContainer()
                .withName("jnlp")
                .addNewEnv()
                .withName("JENKINS_AGENT_WORKDIR")
                .withValue(workspace.toString())
                .endEnv()
                .addNewVolumeMount()
                .withName(PodTemplateBuilder.WORKSPACE_VOLUME_NAME)
                .withMountPath(workspace.toString())
                .endVolumeMount()
                .endContainer()
                .addNewContainer()
                .withName("main")
                .addNewEnv()
                .withName("JENKINS_CONTAINER_NAME")
                .withValue("main")
                .endEnv()
                .addNewVolumeMount()
                .withName(PodTemplateBuilder.WORKSPACE_VOLUME_NAME)
                .withMountPath(workspace.toString())
                .endVolumeMount()
                .endContainer()
                .endSpec()
                .build();
    }

    private interface Action {
        void run() throws IOException;
    }

    /**
     * Runs everything in this JVM, and after each call looks at the files the way a container could.
     */
    private class LocalChannel implements VirtualChannel {

        private final Set<Object> knownFiles = new HashSet<>();
        private final Map<Path, String> polled = new HashMap<>();
        private Action onBootstrapStarted;

        @Override
        public <V, T extends Throwable> V call(Callable<V, T> callable) throws IOException, T, InterruptedException {
            V result = callable.call();
            inspect();
            return result;
        }

        private void inspect() throws IOException {
            List<Path> files;
            try (var walk = Files.walk(workspace)) {
                files = walk.filter(Files::isRegularFile).toList();
            }
            for (var file : files) {
                // Identifies the file independently of its name, so a renamed file is already known.
                var isNew = knownFiles.add(
                        Files.readAttributes(file, BasicFileAttributes.class).fileKey());
                var name = file.getFileName().toString();
                if (POLLED.contains(name) && !polled.containsKey(file)) {
                    assertFalse(isNew, name + " was created under its final name, so it can be seen incomplete");
                    polled.put(file, Files.readString(file));
                }
            }
            if (onBootstrapStarted != null
                    && files.stream().anyMatch(f -> f.getFileName().toString().startsWith("bootstrap.sh"))) {
                var action = onBootstrapStarted;
                onBootstrapStarted = null;
                action.run();
            }
        }

        Set<String> polledFileNames() {
            var names = new HashSet<String>();
            polled.keySet().forEach(f -> names.add(f.getFileName().toString()));
            return names;
        }

        void assertPolledFilesUnchanged() throws IOException {
            String bootstrap;
            try (var is = ContainerListenDecorator.class.getResourceAsStream("scripts/container-bootstrap.sh")) {
                bootstrap = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            for (var entry : polled.entrySet()) {
                assertEquals(Files.readString(entry.getKey()), entry.getValue(), "content when first seen");
                if (entry.getKey().endsWith("bootstrap.sh")) {
                    assertEquals(bootstrap, entry.getValue());
                }
            }
        }

        @Override
        public <V, T extends Throwable> Future<V> callAsync(Callable<V, T> callable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {}

        @Override
        public void join() {}

        @Override
        public void join(long timeout) {}

        @Override
        public <T> T export(Class<T> type, T instance) {
            return instance;
        }

        @Override
        public void syncLocalIO() {}
    }
}
