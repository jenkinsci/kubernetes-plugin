package org.csanchez.jenkins.plugins.kubernetes;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optionally stores the agent connection secret ({@code JENKINS_SECRET}) in a Kubernetes {@link Secret}
 * instead of a plaintext environment variable on the pod.
 * <p>
 * This feature is disabled by default because it requires additional RBAC permissions
 * (create, update/patch, get, list and delete on {@code secrets}). Enable it per cloud with
 * {@link KubernetesCloud#isAgentSecretEnabled()}.
 */
public final class AgentSecret {
    private static final Logger LOGGER = Logger.getLogger(AgentSecret.class.getName());

    public static final String SECRET_KEY = "jenkins-secret";
    public static final String SECRET_NAME_SUFFIX = "-jenkins-secret";
    /** Label identifying secrets managed by this feature. */
    public static final String LABEL_AGENT_SECRET = "kubernetes.jenkins.io/agent-secret";
    /** Annotation holding the name of the pod the secret belongs to. */
    public static final String ANNOTATION_POD_NAME = "kubernetes.jenkins.io/agent-pod";

    private AgentSecret() {}

    @NonNull
    public static String secretName(@NonNull String agentName) {
        return agentName + SECRET_NAME_SUFFIX;
    }

    /** Creates (or replaces) the secret for the given agent. */
    public static void create(
            @NonNull KubernetesClient client,
            @NonNull String namespace,
            @NonNull String agentName,
            @NonNull String jnlpMac,
            String controllerLabel) {
        SecretBuilder builder = new SecretBuilder()
                .withNewMetadata()
                .withName(secretName(agentName))
                .withNamespace(namespace)
                .addToLabels(LABEL_AGENT_SECRET, "true")
                .addToAnnotations(ANNOTATION_POD_NAME, agentName)
                .endMetadata()
                .withType("Opaque")
                .addToStringData(SECRET_KEY, jnlpMac);
        if (controllerLabel != null) {
            builder.editMetadata()
                    .addToLabels(PodTemplateBuilder.LABEL_KUBERNETES_CONTROLLER, controllerLabel)
                    .endMetadata();
        }
        client.secrets().inNamespace(namespace).resource(builder.build()).createOrReplace();
        LOGGER.log(Level.FINE, "Created secret {0}/{1}", new Object[] {namespace, secretName(agentName)});
    }

    /**
     * Makes the pod the owner of the secret so Kubernetes garbage collects it together with the pod,
     * even if the controller never gets to delete it. Best effort.
     */
    public static void adoptByPod(@NonNull KubernetesClient client, @NonNull Pod pod) {
        ObjectMeta meta = pod.getMetadata();
        if (meta == null || meta.getUid() == null) {
            return;
        }
        String namespace = meta.getNamespace();
        String secretName = secretName(meta.getName());
        try {
            client.secrets()
                    .inNamespace(namespace)
                    .withName(secretName)
                    .edit(s -> new SecretBuilder(s)
                            .editMetadata()
                            .withOwnerReferences(new OwnerReferenceBuilder()
                                    .withApiVersion("v1")
                                    .withKind("Pod")
                                    .withName(meta.getName())
                                    .withUid(meta.getUid())
                                    .build())
                            .endMetadata()
                            .build());
        } catch (KubernetesClientException e) {
            LOGGER.log(Level.WARNING, e, () -> "Unable to set owner of secret " + namespace + "/" + secretName);
        }
    }

    /** Deletes the secret of the given agent, if any. */
    public static void delete(@NonNull KubernetesClient client, @NonNull String namespace, @NonNull String agentName) {
        String secretName = secretName(agentName);
        try {
            List<?> deleted =
                    client.secrets().inNamespace(namespace).withName(secretName).delete();
            LOGGER.log(
                    Level.FINE, "Deleted secret {0}/{1}: {2}", new Object[] {namespace, secretName, !deleted.isEmpty()
                    });
        } catch (KubernetesClientException e) {
            LOGGER.log(Level.WARNING, e, () -> "Failed to delete secret " + namespace + "/" + secretName);
        }
    }
}
