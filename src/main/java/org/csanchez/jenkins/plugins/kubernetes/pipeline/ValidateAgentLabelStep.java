package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.slaves.Cloud;
import hudson.util.ListBoxModel;
import java.io.Serializable;
import java.util.Set;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Pipeline step to fail fast when an agent label expression cannot currently be satisfied
 * by any configured node, cloud, or matching Kubernetes pod template.
 */
public class ValidateAgentLabelStep extends Step implements Serializable {

    private static final long serialVersionUID = 1L;

    private final String label;

    @CheckForNull
    private String cloud;

    @DataBoundConstructor
    public ValidateAgentLabelStep(@NonNull String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    @CheckForNull
    public String getCloud() {
        return cloud;
    }

    @DataBoundSetter
    public void setCloud(@CheckForNull String cloud) {
        this.cloud = Util.fixEmptyAndTrim(cloud);
    }

    @Override
    public StepExecution start(StepContext context) throws Exception {
        return new ValidateAgentLabelStepExecution(this, context);
    }

    @Extension
    public static class DescriptorImpl extends StepDescriptor {

        @Override
        public String getFunctionName() {
            return "validateAgentLabel";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.ValidateAgentLabelStep_displayName();
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class);
        }

        @SuppressWarnings("unused") // by stapler/jelly
        public ListBoxModel doFillCloudItems() {
            ListBoxModel result = new ListBoxModel();
            result.add("—any—", "");
            if (!Jenkins.get().hasPermission(Jenkins.MANAGE)) {
                return result;
            }
            for (Cloud cloud : Jenkins.get().clouds) {
                result.add(cloud.name);
            }
            return result;
        }
    }
}
