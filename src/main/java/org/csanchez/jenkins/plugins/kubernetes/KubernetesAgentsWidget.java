package org.csanchez.jenkins.plugins.kubernetes;

import hudson.Extension;
import hudson.model.Computer;
import hudson.model.Label;
import hudson.model.Queue;
import hudson.widgets.Widget;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;

/** Side panel widget below the build queue showing the agents and queued items per pod template. */
@Extension
public class KubernetesAgentsWidget extends Widget {

    public record TemplateStatus(String name, int busy, int idle, int starting, int queued, Integer cap) {}

    // Computed on render instead of by a PeriodicWork: it only walks in-memory computers and queue items
    public List<TemplateStatus> getTemplates() {
        Jenkins jenkins = Jenkins.get();
        Computer[] computers = jenkins.getComputers();
        List<Queue.BuildableItem> buildable = Queue.getInstance().getBuildableItems();
        List<TemplateStatus> result = new ArrayList<>();
        // Like the provisioner, a queued item counts only for the first template matching its label,
        // including templates of clouds that are not shown
        Set<Queue.BuildableItem> counted = new HashSet<>();
        for (KubernetesCloud cloud : jenkins.clouds.getAll(KubernetesCloud.class)) {
            for (PodTemplate template : cloud.getTemplates()) {
                int queued = 0;
                for (Queue.BuildableItem item : buildable) {
                    Label label = item.getAssignedLabel();
                    if (label != null && label.matches(template.getLabelSet()) && counted.add(item)) {
                        queued++;
                    }
                }
                if (cloud.isShowAgentsWidget()) {
                    result.add(status(cloud, template, computers, queued));
                }
            }
        }
        return result;
    }

    private static TemplateStatus status(
            KubernetesCloud cloud, PodTemplate template, Computer[] computers, int queued) {
        int busy = 0;
        int idle = 0;
        int starting = 0;
        for (Computer computer : computers) {
            if (computer.getNode() instanceof KubernetesSlave agent
                    && cloud.name.equals(agent.getCloudName())
                    && template.getId().equals(agent.getTemplateId())) {
                if (computer.isOffline()) {
                    starting++;
                } else if (computer.countBusy() > 0) {
                    busy++;
                } else {
                    idle++;
                }
            }
        }
        // setInstanceCap stores "unlimited" as Integer.MAX_VALUE
        Integer cap = template.getInstanceCap() == Integer.MAX_VALUE ? null : template.getInstanceCap();
        return new TemplateStatus(template.getName(), busy, idle, starting, queued, cap);
    }
}
