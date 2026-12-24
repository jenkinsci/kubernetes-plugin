package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.ExtensionList;
import hudson.model.Result;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner;
import hudson.util.ListBoxModel;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesFolderProperty;
import org.csanchez.jenkins.plugins.kubernetes.PodTemplate;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.SnippetizerTester;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@Issue("https://github.com/jenkinsci/kubernetes-plugin/issues/2883")
@WithJenkins
class ValidateAgentLabelStepTest {

    private JenkinsRule r;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        r = rule;
    }

    @Test
    void configRoundTrip() throws Exception {
        SnippetizerTester st = new SnippetizerTester(r);
        ValidateAgentLabelStep step = new ValidateAgentLabelStep("jdk25");
        st.assertRoundTrip(step, "validateAgentLabel 'jdk25'");

        step.setCloud("kubernetes");
        st.assertRoundTrip(step, "validateAgentLabel cloud: 'kubernetes', label: 'jdk25'");
    }

    @Test
    void failsFastOnMissingTemplate() throws Exception {
        KubernetesCloud cloud = new KubernetesCloud("kubernetes");
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        cloud.addTemplate(template);
        r.jenkins.clouds.add(cloud);

        WorkflowJob job = r.createProject(WorkflowJob.class, "missing-label");
        job.setDefinition(new CpsFlowDefinition("validateAgentLabel 'repro-no-such-k8s-template-20260930'", true));
        WorkflowRun run = r.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
        r.assertLogContains("repro-no-such-k8s-template-20260930", run);
    }

    @Test
    void succeedsWhenMatchingTemplateExists() throws Exception {
        KubernetesCloud cloud = new KubernetesCloud("kubernetes");
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        cloud.addTemplate(template);
        r.jenkins.clouds.add(cloud);

        WorkflowJob job = r.createProject(WorkflowJob.class, "existing-label");
        job.setDefinition(new CpsFlowDefinition("validateAgentLabel 'jdk25'", true));
        r.buildAndAssertSuccess(job);
    }

    @Test
    void respectsExplicitCloudAndFolderRestrictions() throws Exception {
        KubernetesCloud restricted = new KubernetesCloud("k8s-restricted");
        restricted.setUsageRestricted(true);
        PodTemplate template = new PodTemplate();
        template.setName("jdk25");
        template.setLabel("jdk25");
        restricted.addTemplate(template);
        r.jenkins.clouds.add(restricted);

        Folder deniedFolder = r.jenkins.createProject(Folder.class, "denied");
        WorkflowJob deniedJob = deniedFolder.createProject(WorkflowJob.class, "pipeline");
        deniedJob.setDefinition(
                new CpsFlowDefinition("validateAgentLabel label: 'jdk25', cloud: 'k8s-restricted'", true));
        WorkflowRun deniedRun = r.assertBuildStatus(Result.FAILURE, deniedJob.scheduleBuild2(0));
        assertThat(JenkinsRule.getLog(deniedRun), containsString("k8s-restricted"));

        Folder allowedFolder = r.jenkins.createProject(Folder.class, "allowed");
        KubernetesFolderProperty prop = new KubernetesFolderProperty();
        prop.setPermittedClouds(List.of("k8s-restricted"));
        allowedFolder.addProperty(prop);
        WorkflowJob allowedJob = allowedFolder.createProject(WorkflowJob.class, "pipeline");
        allowedJob.setDefinition(
                new CpsFlowDefinition("validateAgentLabel label: 'jdk25', cloud: 'k8s-restricted'", true));
        r.buildAndAssertSuccess(allowedJob);
    }

    @Test
    void doFillCloudItemsListsAllClouds() {
        r.jenkins.clouds.add(new KubernetesCloud("k8s"));
        r.jenkins.clouds.add(new SimpleCloud("other"));

        ListBoxModel items = ExtensionList.lookupSingleton(ValidateAgentLabelStep.DescriptorImpl.class)
                .doFillCloudItems();
        List<String> values = items.stream().map(option -> option.value).collect(Collectors.toList());
        assertThat(values, containsInAnyOrder("", "k8s", "other"));
    }

    private static final class SimpleCloud extends Cloud {
        SimpleCloud(String name) {
            super(name);
        }

        @Override
        public Collection<NodeProvisioner.PlannedNode> provision(CloudState state, int excessWorkload) {
            return Collections.emptyList();
        }

        @Override
        public boolean canProvision(CloudState state) {
            return false;
        }
    }
}
