package org.csanchez.jenkins.plugins.kubernetes;

import static org.junit.jupiter.api.Assertions.*;

import hudson.slaves.JNLPLauncher;
import hudson.slaves.RetentionStrategy;
import hudson.slaves.SlaveComputer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class ReservationSessionTest {
    @RegisterExtension
    final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    public static final class NoLaunch extends RetentionStrategy<SlaveComputer> {
        @Override
        public long check(SlaveComputer computer) {
            return 60;
        }

        @Override
        public void start(SlaveComputer computer) {}
    }

    @Test
    void persistedAgentOutlivesItsTemplate() throws Throwable {
        sessions.then(r -> {
            var cloud = new KubernetesCloud("local");
            cloud.setServerUrl("https://127.0.0.1:1");
            cloud.setContainerCap(1);
            r.jenkins.clouds.add(cloud);
            var template = new PodTemplate();
            template.setName("dynamic");
            cloud.addDynamicTemplate(template);
            var agent = KubernetesSlave.builder()
                    .name("persisted")
                    .cloud(cloud)
                    .podTemplate(template)
                    .computerLauncher(new JNLPLauncher())
                    .retentionStrategy(new NoLaunch())
                    .build();
            r.jenkins.addNode(agent);
            assertNotNull(agent.getTemplateOrNull());
            r.jenkins.save();
        });
        sessions.then(r -> {
            var cloud = (KubernetesCloud) r.jenkins.getCloud("local");
            var agent = (KubernetesSlave) r.jenkins.getNode("persisted");
            assertNotNull(agent);
            assertNull(agent.getTemplateOrNull());
            var next = new PodTemplate();
            next.setName("next");
            var limits = KubernetesProvisioningLimits.get();
            assertFalse(limits.register(cloud, next, 1));
            assertEquals(1, limits.getGlobalCount("local"));
            assertEquals(1, limits.getPodTemplateCount(agent.getTemplateId()));
            r.jenkins.removeNode(agent);
            assertNull(r.jenkins.getNode("persisted"));
            assertEquals(0, limits.getGlobalCount("local"));
            assertEquals(0, limits.getPodTemplateCount(agent.getTemplateId()));
            assertTrue(limits.register(cloud, next, 1));
            limits.unregister(cloud, next, 1);
        });
    }
}
