package org.csanchez.jenkins.plugins.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Queue;
import java.util.List;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesAgentsWidget.TemplateStatus;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class KubernetesAgentsWidgetTest {

    @Test
    void showsTemplatesOfEnabledCloudsAndCountsQueuedItemsOnce(JenkinsRule j) throws Exception {
        KubernetesCloud hiddenCloud = cloud("hidden", false, template("hidden-maven", "maven", 1));
        KubernetesCloud shownCloud =
                cloud("shown", true, template("maven", "maven", -1), template("gradle", "gradle maven", 3));
        j.jenkins.clouds.add(hiddenCloud);
        j.jenkins.clouds.add(shownCloud);

        schedule(j, "maven");
        schedule(j, "gradle");
        schedule(j, "gradle");
        schedule(j, "other");
        Queue.getInstance().maintain();
        assertEquals(4, Queue.getInstance().getBuildableItems().size());

        assertEquals(
                List.of(new TemplateStatus("maven", 0, 0, 0, 0, null), new TemplateStatus("gradle", 0, 0, 0, 2, 3)),
                new KubernetesAgentsWidget().getTemplates());
    }

    @Test
    void emptyWithoutEnabledCloud(JenkinsRule j) {
        j.jenkins.clouds.add(cloud("kubernetes", false, template("maven", "maven", 1)));

        assertEquals(List.of(), new KubernetesAgentsWidget().getTemplates());
    }

    private static KubernetesCloud cloud(String name, boolean showAgentsWidget, PodTemplate... templates) {
        KubernetesCloud cloud = new KubernetesCloud(name);
        cloud.setShowAgentsWidget(showAgentsWidget);
        cloud.setTemplates(List.of(templates));
        return cloud;
    }

    private static PodTemplate template(String name, String labels, int instanceCap) {
        PodTemplate template = new PodTemplate();
        template.setName(name);
        template.setLabel(labels);
        template.setInstanceCap(instanceCap);
        return template;
    }

    private static void schedule(JenkinsRule j, String label) throws Exception {
        FreeStyleProject project = j.createFreeStyleProject();
        project.setAssignedLabel(Label.get(label));
        project.scheduleBuild2(0);
    }
}
