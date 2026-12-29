package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import hudson.model.Label;
import io.fabric8.kubernetes.api.model.PodSecurityContext;
import java.util.List;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesSlave;
import org.csanchez.jenkins.plugins.kubernetes.PodTemplate;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Checks that fields of the {@code podTemplate} step reach the pod definition. Does not need a Kubernetes cluster.
 */
@WithJenkins
class PodTemplateStepFieldsTest {

    private JenkinsRule r;
    private KubernetesCloud cloud;

    @BeforeEach
    void beforeEach(JenkinsRule rule) {
        r = rule;
        cloud = new KubernetesCloud("kubernetes");
        cloud.setServerUrl("http://127.0.0.1:1");
        cloud.setJenkinsUrl("http://jenkins.example/");
        r.jenkins.clouds.add(cloud);
    }

    @Test
    void supplementalGroups() throws Exception {
        PodSecurityContext context = securityContextOf("""
                podTemplate(cloud: 'kubernetes', label: 'test', supplementalGroups: '5001,5002') {
                    semaphore 'pod'
                }
                """);
        assertNotNull(context);
        assertEquals(List.of(5001L, 5002L), context.getSupplementalGroups());
    }

    @Test
    void supplementalGroupsDeclarative() throws Exception {
        PodSecurityContext context = securityContextOf("""
                pipeline {
                    agent {
                        kubernetes {
                            cloud 'kubernetes'
                            label 'test'
                            supplementalGroups '5001,5002'
                        }
                    }
                    stages {
                        stage('test') {
                            steps {
                                echo 'hello'
                            }
                        }
                    }
                }
                """);
        assertNotNull(context);
        assertEquals(List.of(5001L, 5002L), context.getSupplementalGroups());
    }

    @Test
    void supplementalGroupsOverridesParent() throws Exception {
        addParent();
        PodSecurityContext context = securityContextOf("""
                podTemplate(cloud: 'kubernetes', label: 'test', inheritFrom: 'parent', supplementalGroups: '5001,5002') {
                    semaphore 'pod'
                }
                """);
        assertNotNull(context);
        assertEquals(List.of(5001L, 5002L), context.getSupplementalGroups());
    }

    @Test
    void supplementalGroupsInheritedWhenUnset() throws Exception {
        addParent();
        PodSecurityContext context = securityContextOf("""
                podTemplate(cloud: 'kubernetes', label: 'test', inheritFrom: 'parent') {
                    semaphore 'pod'
                }
                """);
        assertNotNull(context);
        assertEquals(List.of(7001L), context.getSupplementalGroups());
    }

    @Test
    void supplementalGroupsUnset() throws Exception {
        assertNull(securityContextOf("""
                podTemplate(cloud: 'kubernetes', label: 'test') {
                    semaphore 'pod'
                }
                """));
    }

    private void addParent() {
        PodTemplate parent = new PodTemplate();
        parent.setName("parent");
        parent.setSupplementalGroups("7001");
        cloud.addTemplate(parent);
    }

    private PodSecurityContext securityContextOf(String script) throws Exception {
        WorkflowJob p = r.createProject(WorkflowJob.class);
        p.setDefinition(new CpsFlowDefinition(script, true));
        WorkflowRun b = p.scheduleBuild2(0).waitForStart();
        try {
            PodTemplate template = cloud.getTemplate(Label.get("test"));
            while (template == null && b.isBuilding()) {
                Thread.sleep(100);
                template = cloud.getTemplate(Label.get("test"));
            }
            assertNotNull(template, "the build ended before it added its pod template");
            template = cloud.getUnwrappedTemplate(template);
            KubernetesSlave agent =
                    KubernetesSlave.builder().podTemplate(template).cloud(cloud).build();
            return template.build(agent).getSpec().getSecurityContext();
        } finally {
            b.doKill();
            r.waitForCompletion(b);
        }
    }
}
