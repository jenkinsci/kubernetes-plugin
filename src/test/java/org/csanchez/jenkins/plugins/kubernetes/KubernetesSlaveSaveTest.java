package org.csanchez.jenkins.plugins.kubernetes;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.slaves.ComputerListener;
import hudson.slaves.RetentionStrategy;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Utils;
import java.io.File;
import java.util.concurrent.TimeUnit;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@EnableKubernetesMockClient
class KubernetesSlaveSaveTest {

    private JenkinsRule j;
    private KubernetesMockServer server;
    private KubernetesClient client;
    private KubernetesCloud cloud;
    private PodTemplate template;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        j = rule;
        cloud = new KubernetesCloud("k8s");
        cloud.setServerUrl(client.getMasterUrl().toString());
        cloud.setNamespace("foo");
        cloud.setSkipTlsVerify(true);
        template = new PodTemplate("quota");
        template.setName("quota");
        cloud.addTemplate(template);
        j.jenkins.clouds.add(cloud);
    }

    @AfterEach
    void afterEach() {
        KubernetesClientProvider.invalidateAll();
    }

    @Issue("JENKINS-75945")
    @Test
    void nodeDirectoryIsRemovedWhenPodCreationFailsBeforeNodeIsSaved() throws Exception {
        rejectPods();
        KubernetesSlave node = newNode();
        WaitForRemoval.node = node;
        WaitForRemoval.addingThread = Thread.currentThread();

        // Starts the launcher first, and only then writes config.xml.
        j.jenkins.addNode(node);

        assertTrue(WaitForRemoval.removedBeforeSave, "launch should have failed before the node was saved");
        assertFalse(nodeDir(node).exists(), "node directory should not be left behind");
    }

    @Test
    void removedNodeIsNotSavedAgain() throws Exception {
        KubernetesSlave node = newNode();
        node.setRetentionStrategy(new RetentionStrategy.Demand(1, 1)); // not launched automatically
        j.jenkins.addNode(node);
        assertTrue(new File(nodeDir(node), "config.xml").isFile());

        j.jenkins.removeNode(node);
        assertFalse(nodeDir(node).exists());

        node.save();
        assertFalse(nodeDir(node).exists(), "a removed node should not be written again");
    }

    private KubernetesSlave newNode() throws Exception {
        return KubernetesSlave.builder().podTemplate(template).cloud(cloud).build();
    }

    private File nodeDir(KubernetesSlave node) {
        return new File(j.jenkins.getRootDir(), "nodes/" + node.getNodeName());
    }

    /**
     * {@link Jenkins#addNode} notifies computer listeners after starting the launch and before saving the node, so
     * blocking here makes the failed launch always win the race.
     */
    @TestExtension("nodeDirectoryIsRemovedWhenPodCreationFailsBeforeNodeIsSaved")
    public static class WaitForRemoval extends ComputerListener {
        static KubernetesSlave node;
        static boolean removedBeforeSave;
        static Thread addingThread;

        @Override
        public void onConfigurationChange() {
            if (Thread.currentThread() == addingThread && !removedBeforeSave) {
                // Jenkins drops the computer only after it has deleted the node directory.
                await().atMost(30, TimeUnit.SECONDS).until(() -> node.toComputer() == null);
                removedBeforeSave = Jenkins.get().getNode(node.getNodeName()) == null;
            }
        }
    }

    private void rejectPods() {
        server.expect()
                .get()
                .withPath(podsPath())
                .andReturn(
                        200,
                        new PodListBuilder()
                                .withNewMetadata()
                                .withResourceVersion("1")
                                .endMetadata()
                                .build())
                .always();
        server.expect()
                .post()
                .withPath("/api/v1/namespaces/foo/pods")
                .andReturn(
                        403,
                        new StatusBuilder()
                                .withCode(403)
                                .withReason("Forbidden")
                                .withMessage("pods \"quota\" is forbidden: exceeded quota: compute-resources")
                                .build())
                .always();
    }

    /** Path of the request made by {@link KubernetesCloud#registerPodInformer}. */
    private String podsPath() {
        String selector = "jenkins=slave,kubernetes.jenkins.io/controller="
                + PodTemplateUtils.sanitizeLabel(j.jenkins.getRootUrl());
        return "/api/v1/namespaces/foo/pods?labelSelector=" + Utils.toUrlEncoded(selector) + "&resourceVersion=0";
    }
}
