package org.csanchez.jenkins.plugins.kubernetes;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.AbortException;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.slaves.Cloud;
import hudson.slaves.DumbSlave;
import hudson.slaves.NodeProvisioner;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@Issue("https://github.com/jenkinsci/kubernetes-plugin/issues/2883")
@WithJenkins
class AgentLabelValidatorTest {

    private JenkinsRule j;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void rejectsNullAndBlankLabel() {
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate(null));
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate(""));
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate("   "));
    }

    @Test
    void rejectsInvalidLabelExpression() {
        AbortException ex = assertThrows(AbortException.class, () -> AgentLabelValidator.validate("linux &&"));
        assertThat(ex.getMessage(), containsString("Invalid agent label expression"));
        assertThat(ex.getMessage(), containsString("linux &&"));
    }

    @Test
    void acceptsMatchingStaticPodTemplateAndCompoundExpression() {
        KubernetesCloud cloud = new KubernetesCloud("kubernetes");
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("linux jdk25");
        cloud.addTemplate(template);
        j.jenkins.clouds.add(cloud);

        assertDoesNotThrow(() -> AgentLabelValidator.validate("jdk25"));
        assertDoesNotThrow(() -> AgentLabelValidator.validate("linux && jdk25"));
        assertDoesNotThrow(() -> AgentLabelValidator.validate("jdk25 || missing"));
    }

    @Test
    void acceptsDynamicTemplateAddedAfterPriorMissingValidation() {
        KubernetesCloud cloud = new KubernetesCloud("kubernetes");
        j.jenkins.clouds.add(cloud);

        AbortException ex = assertThrows(AbortException.class, () -> AgentLabelValidator.validate("dynamic-label"));
        assertThat(ex.getMessage(), containsString("dynamic-label"));

        PodTemplate dynamic = new PodTemplate();
        dynamic.setName("dyn");
        dynamic.setLabel("dynamic-label");
        cloud.addDynamicTemplate(dynamic);
        try {
            // Ensures Label.getClouds() caching does not cause stale failures.
            assertDoesNotThrow(() -> AgentLabelValidator.validate("dynamic-label"));
        } finally {
            cloud.removeDynamicTemplate(dynamic);
        }
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate("dynamic-label"));
    }

    @Test
    void rejectsMissingTemplateWithActionableMessage() {
        KubernetesCloud cloud = new KubernetesCloud("kubernetes");
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        cloud.addTemplate(template);
        j.jenkins.clouds.add(cloud);

        AbortException ex = assertThrows(
                AbortException.class, () -> AgentLabelValidator.validate("repro-no-such-k8s-template-20260930"));
        assertThat(ex.getMessage(), containsString("repro-no-such-k8s-template-20260930"));
    }

    @Test
    void ignoresZeroExecutorControllerAndAcceptsNodeWithExecutors() throws Exception {
        j.jenkins.setNumExecutors(0);
        j.jenkins.setLabelString("jdk25");
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate("jdk25"));

        DumbSlave slave = j.createSlave(Label.get("jdk25"));
        slave.setNumExecutors(1);
        assertDoesNotThrow(() -> AgentLabelValidator.validate("jdk25"));
    }

    @Test
    void acceptsNonKubernetesCloudThatCanProvision() {
        j.jenkins.clouds.add(new TestCloud("other", "custom-cloud-label"));

        assertDoesNotThrow(() -> AgentLabelValidator.validate("custom-cloud-label"));
        assertThrows(AbortException.class, () -> AgentLabelValidator.validate("other-missing-label"));
    }

    private static final class TestCloud extends Cloud {
        private final String supportedLabel;

        TestCloud(String name, String supportedLabel) {
            super(name);
            this.supportedLabel = supportedLabel;
        }

        @Override
        public Collection<NodeProvisioner.PlannedNode> provision(CloudState state, int excessWorkload) {
            return Collections.emptyList();
        }

        @Override
        public boolean canProvision(CloudState state) {
            return state.getLabel() != null
                    && supportedLabel.equals(state.getLabel().getName());
        }
    }

    @Test
    void respectsFolderRestrictionForKubernetesCloud() throws Exception {
        KubernetesCloud restricted = new KubernetesCloud("restricted-k8s");
        restricted.setUsageRestricted(true);
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        restricted.addTemplate(template);
        j.jenkins.clouds.add(restricted);

        Folder deniedFolder = j.jenkins.createProject(Folder.class, "denied");
        FreeStyleProject deniedJob = deniedFolder.createProject(FreeStyleProject.class, "job");
        AbortException ex =
                assertThrows(AbortException.class, () -> AgentLabelValidator.validate("jdk25", null, deniedJob));
        assertThat(ex.getMessage(), containsString("restricted-k8s"));

        Folder allowedFolder = j.jenkins.createProject(Folder.class, "allowed");
        KubernetesFolderProperty prop = new KubernetesFolderProperty();
        prop.setPermittedClouds(List.of("restricted-k8s"));
        allowedFolder.addProperty(prop);
        FreeStyleProject allowedJob = allowedFolder.createProject(FreeStyleProject.class, "job");
        assertDoesNotThrow(() -> AgentLabelValidator.validate("jdk25", null, allowedJob));
    }

    @Test
    void validatesAgainstExplicitCloudName() throws Exception {
        KubernetesCloud k8sA = new KubernetesCloud("k8s-a");
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        k8sA.addTemplate(template);
        KubernetesCloud k8sB = new KubernetesCloud("k8s-b");
        j.jenkins.clouds.add(k8sA);
        j.jenkins.clouds.add(k8sB);

        assertDoesNotThrow(() -> AgentLabelValidator.validate("jdk25", "k8s-a", null));

        AbortException missingInB =
                assertThrows(AbortException.class, () -> AgentLabelValidator.validate("jdk25", "k8s-b", null));
        assertThat(missingInB.getMessage(), containsString("k8s-b"));

        AbortException unknownCloud =
                assertThrows(AbortException.class, () -> AgentLabelValidator.validate("jdk25", "no-such-cloud", null));
        assertThat(unknownCloud.getMessage(), containsString("no-such-cloud"));

        k8sA.setUsageRestricted(true);
        Folder deniedFolder = j.jenkins.createProject(Folder.class, "denied");
        FreeStyleProject deniedJob = deniedFolder.createProject(FreeStyleProject.class, "job");
        AbortException restrictedEx =
                assertThrows(AbortException.class, () -> AgentLabelValidator.validate("jdk25", "k8s-a", deniedJob));
        assertThat(restrictedEx.getMessage(), containsString("k8s-a"));
        assertThat(restrictedEx.getMessage(), containsString("not authorized"));
    }
}
