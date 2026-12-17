package org.csanchez.jenkins.plugins.kubernetes;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Checks that pod informers started by a {@link KubernetesCloud} are stopped once that cloud instance is no longer
 * part of the Jenkins configuration.
 */
@WithJenkins
@EnableKubernetesMockClient(crud = true)
class KubernetesCloudInformerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private JenkinsRule j;

    private KubernetesMockServer server;
    private KubernetesClient client;

    @TempDir
    Path tmp;

    private final List<KubernetesCloud> seenClouds = new ArrayList<>();

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        j = rule;
    }

    @AfterEach
    void afterEach() throws Exception {
        for (KubernetesCloud cloud : seenClouds) {
            for (SharedIndexInformer<Pod> informer : informers(cloud).values()) {
                informer.stop();
            }
        }
        KubernetesClientProvider.invalidateAll();
    }

    @Test
    void uiReconfigureStopsInformerOfReplacedCloud() throws Exception {
        KubernetesCloud cloud = addCloud("kubernetes", "foo");
        SharedIndexInformer<Pod> oldInformer = startInformer(cloud, "foo");

        j.submit(j.createWebClient().goTo("cloud/kubernetes/configure").getFormByName("config"));

        KubernetesCloud replacement = currentCloud("kubernetes");
        assertThat("UI save creates a new cloud instance", replacement, not(sameInstance(cloud)));
        awaitStopped(oldInformer);
        assertTrue(informers(cloud).isEmpty(), "informer map of the replaced cloud is cleared");
    }

    @Test
    void jcascReapplyKeepsOneInformerPerNamespace() throws Exception {
        Path yaml = tmp.resolve("jenkins.yaml");
        Files.writeString(
                yaml,
                "jenkins:\n"
                        + "  clouds:\n"
                        + "    - kubernetes:\n"
                        + "        name: \"kubernetes\"\n"
                        + "        serverUrl: \"" + client.getMasterUrl() + "\"\n"
                        + "        namespace: \"foo\"\n"
                        + "        skipTlsVerify: true\n",
                StandardCharsets.UTF_8);

        ConfigurationAsCode.get().configure(yaml.toString());
        KubernetesCloud first = currentCloud("kubernetes");
        SharedIndexInformer<Pod> firstInformer = startInformer(first, "foo");

        ConfigurationAsCode.get().configure(yaml.toString());
        KubernetesCloud second = currentCloud("kubernetes");
        assertThat("JCasC creates a new cloud instance", second, not(sameInstance(first)));
        awaitStopped(firstInformer);
        SharedIndexInformer<Pod> secondInformer = startInformer(second, "foo");

        List<SharedIndexInformer<Pod>> running = new ArrayList<>();
        for (KubernetesCloud cloud : seenClouds) {
            for (SharedIndexInformer<Pod> informer : informers(cloud).values()) {
                if (informer.isRunning()) {
                    running.add(informer);
                }
            }
        }
        assertThat("one running informer for namespace foo", running, hasSize(1));
        assertSame(secondInformer, running.get(0));
    }

    @Test
    void removingCloudStopsItsInformers() throws Exception {
        KubernetesCloud cloud = addCloud("kubernetes", "foo");
        SharedIndexInformer<Pod> fooInformer = startInformer(cloud, "foo");
        SharedIndexInformer<Pod> barInformer = startInformer(cloud, "bar");

        j.jenkins.clouds.remove(cloud);

        awaitStopped(fooInformer);
        awaitStopped(barInformer);
        assertTrue(informers(cloud).isEmpty(), "informer map of the removed cloud is cleared");
    }

    @Test
    void unchangedSaveKeepsInformerOfLiveCloud() throws Exception {
        KubernetesCloud cloud = addCloud("kubernetes", "foo");
        SharedIndexInformer<Pod> informer = startInformer(cloud, "foo");

        j.jenkins.save();

        assertSame(cloud, currentCloud("kubernetes"));
        assertTrue(informer.isRunning(), "informer of the live cloud is still running");
        assertTrue(informer.isWatching(), "informer of the live cloud is still watching");
        assertSame(informer, informers(cloud).get("foo"));
    }

    private KubernetesCloud addCloud(String name, String namespace) throws Exception {
        KubernetesCloud cloud = new KubernetesCloud(name);
        cloud.setServerUrl(client.getMasterUrl().toString());
        cloud.setNamespace(namespace);
        cloud.setSkipTlsVerify(true);
        j.jenkins.clouds.add(cloud);
        seenClouds.add(cloud);
        return cloud;
    }

    private KubernetesCloud currentCloud(String name) {
        KubernetesCloud cloud = (KubernetesCloud) j.jenkins.getCloud(name);
        assertNotNull(cloud, "cloud " + name + " is configured");
        if (seenClouds.stream().noneMatch(c -> c == cloud)) {
            seenClouds.add(cloud);
        }
        return cloud;
    }

    private SharedIndexInformer<Pod> startInformer(KubernetesCloud cloud, String namespace) throws Exception {
        KubernetesSlave node = mock(KubernetesSlave.class);
        when(node.getNamespace()).thenReturn(namespace);
        cloud.registerPodInformer(node);
        SharedIndexInformer<Pod> informer = informers(cloud).get(namespace);
        assertNotNull(informer, "informer registered for namespace " + namespace);
        await().atMost(TIMEOUT).until(informer::isWatching);
        return informer;
    }

    private static void awaitStopped(SharedIndexInformer<Pod> informer) {
        await("informer stopped").atMost(TIMEOUT).until(() -> !informer.isRunning());
        assertFalse(informer.isWatching(), "informer watch is closed");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, SharedIndexInformer<Pod>> informers(KubernetesCloud cloud) throws Exception {
        Field field = KubernetesCloud.class.getDeclaredField("informers");
        field.setAccessible(true);
        Map<String, SharedIndexInformer<Pod>> map = (Map<String, SharedIndexInformer<Pod>>) field.get(cloud);
        return map == null ? Map.of() : map;
    }
}
