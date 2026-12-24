package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import hudson.model.Run;
import org.csanchez.jenkins.plugins.kubernetes.AgentLabelValidator;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;

/**
 * Execution for {@link ValidateAgentLabelStep}.
 */
public class ValidateAgentLabelStepExecution extends SynchronousNonBlockingStepExecution<Void> {

    private static final long serialVersionUID = 1L;

    private final ValidateAgentLabelStep step;

    ValidateAgentLabelStepExecution(ValidateAgentLabelStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    protected Void run() throws Exception {
        Run<?, ?> run = getContext().get(Run.class);
        AgentLabelValidator.validate(step.getLabel(), step.getCloud(), run != null ? run.getParent() : null);
        return null;
    }
}
