package org.csanchez.jenkins.plugins.kubernetes;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.Util;
import hudson.model.Job;
import hudson.model.Label;
import hudson.model.Node;
import hudson.slaves.Cloud;
import java.util.LinkedHashSet;
import java.util.Set;
import jenkins.model.Jenkins;

/**
 * Opt-in fail-fast validator that checks whether an agent label expression can be satisfied
 * by a currently configured node, cloud, or matching Kubernetes pod template.
 */
public final class AgentLabelValidator {

    private AgentLabelValidator() {}

    /**
     * Validates that the given label expression can be satisfied by at least one configured node,
     * cloud, or matching Kubernetes pod template.
     *
     * @param labelExpression the Jenkins label expression to validate
     * @throws AbortException if the label is empty, invalid, or cannot currently be satisfied
     */
    public static void validate(@CheckForNull String labelExpression) throws AbortException {
        validate(labelExpression, null, null);
    }

    /**
     * Validates that the given label expression can be satisfied by at least one configured node
     * or cloud (or the specified cloud when {@code cloudName} is non-blank), respecting
     * {@link KubernetesFolderProperty} restrictions when {@code job} is provided.
     *
     * @param labelExpression the Jenkins label expression to validate
     * @param cloudName       optional cloud name to restrict validation to
     * @param job             optional job used to evaluate folder-level cloud authorization
     * @throws AbortException if the label is empty, invalid, or cannot currently be satisfied
     */
    public static void validate(
            @CheckForNull String labelExpression, @CheckForNull String cloudName, @CheckForNull Job<?, ?> job)
            throws AbortException {
        String trimmedLabel = Util.fixEmptyAndTrim(labelExpression);
        if (trimmedLabel == null) {
            throw new AbortException(Messages.AgentLabelValidator_emptyLabel());
        }

        Label parsedLabel;
        try {
            parsedLabel = Label.parseExpression(trimmedLabel);
        } catch (IllegalArgumentException e) {
            throw new AbortException(Messages.AgentLabelValidator_invalidExpression(trimmedLabel, e.getMessage()));
        }

        Jenkins jenkins = Jenkins.get();
        String trimmedCloud = Util.fixEmptyAndTrim(cloudName);
        if (trimmedCloud != null) {
            validateAgainstCloud(jenkins, trimmedCloud, trimmedLabel, parsedLabel, job);
            return;
        }

        // Check live nodes and clouds directly to avoid relying on stale Label caches.
        Set<String> restrictedMatchingClouds = new LinkedHashSet<>();
        if (nodeCanSatisfy(jenkins, parsedLabel, job, restrictedMatchingClouds)) {
            return;
        }
        for (Node node : jenkins.getNodes()) {
            if (nodeCanSatisfy(node, parsedLabel, job, restrictedMatchingClouds)) {
                return;
            }
        }

        // Check clouds directly because Label#getClouds() is cached and not reset by dynamic PodTemplateMap changes.
        for (Cloud cloud : jenkins.clouds) {
            if (cloud instanceof KubernetesCloud k8sCloud) {
                if (!k8sCloud.getTemplatesFor(parsedLabel).isEmpty()) {
                    if (isCloudAllowed(k8sCloud, job)) {
                        return;
                    }
                    restrictedMatchingClouds.add(k8sCloud.name);
                }
            } else if (cloud.canProvision(new Cloud.CloudState(parsedLabel, 0))) {
                return;
            }
        }

        if (!restrictedMatchingClouds.isEmpty()) {
            throw new AbortException(Messages.AgentLabelValidator_onlyRestrictedClouds(
                    trimmedLabel, String.join(", ", restrictedMatchingClouds)));
        }
        throw new AbortException(Messages.AgentLabelValidator_noMatchingNodeOrCloud(trimmedLabel));
    }

    private static void validateAgainstCloud(
            @NonNull Jenkins jenkins,
            @NonNull String cloudName,
            @NonNull String rawLabel,
            @NonNull Label parsedLabel,
            @CheckForNull Job<?, ?> job)
            throws AbortException {
        Cloud cloud = jenkins.getCloud(cloudName);
        if (cloud == null) {
            throw new AbortException(Messages.AgentLabelValidator_cloudNotFound(cloudName));
        }

        if (cloud instanceof KubernetesCloud k8sCloud) {
            if (k8sCloud.getTemplatesFor(parsedLabel).isEmpty()) {
                throw new AbortException(Messages.AgentLabelValidator_noTemplateInCloud(rawLabel, k8sCloud.name));
            }
            if (!isCloudAllowed(k8sCloud, job)) {
                throw new AbortException(Messages.AgentLabelValidator_restrictedCloud(rawLabel, k8sCloud.name));
            }
            return;
        }

        if (!cloud.canProvision(new Cloud.CloudState(parsedLabel, 0))) {
            throw new AbortException(Messages.AgentLabelValidator_cloudCannotProvision(rawLabel, cloud.name));
        }
    }

    private static boolean nodeCanSatisfy(
            @NonNull Node node,
            @NonNull Label label,
            @CheckForNull Job<?, ?> job,
            @NonNull Set<String> restrictedMatchingClouds) {
        if (node.getNumExecutors() <= 0 || !label.matches(node)) {
            return false;
        }
        if (node instanceof KubernetesSlave k8sSlave) {
            KubernetesCloud cloud = k8sSlave.getKubernetesCloud();
            if (!isCloudAllowed(cloud, job)) {
                restrictedMatchingClouds.add(cloud.name);
                return false;
            }
        }
        return true;
    }

    private static boolean isCloudAllowed(@NonNull KubernetesCloud cloud, @CheckForNull Job<?, ?> job) {
        if (!cloud.isUsageRestricted()) {
            return true;
        }
        return job != null && KubernetesFolderProperty.isAllowed(cloud, job);
    }
}
