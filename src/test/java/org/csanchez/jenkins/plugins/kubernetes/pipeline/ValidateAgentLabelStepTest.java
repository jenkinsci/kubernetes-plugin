package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import hudson.model.Result;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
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
}
