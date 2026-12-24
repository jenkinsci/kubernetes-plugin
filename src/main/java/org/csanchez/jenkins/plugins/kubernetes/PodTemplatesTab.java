package org.csanchez.jenkins.plugins.kubernetes;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import java.util.Collection;
import java.util.Set;
import jenkins.model.Jenkins;
import jenkins.model.Tab;
import jenkins.model.TransientActionFactory;

/**
 * The tab of a cloud's pod templates, on the cloud's page.
 */
public final class PodTemplatesTab extends Tab {

    public PodTemplatesTab(KubernetesCloud cloud) {
        super(cloud);
    }

    @Override
    public String getDisplayName() {
        return Messages.PodTemplatesTab_displayName();
    }

    @Override
    public String getIconFileName() {
        return "symbol-details";
    }

    @Override
    public String getUrlName() {
        return "templates";
    }

    @Extension
    public static final class Factory extends TransientActionFactory<KubernetesCloud> {

        @Override
        public Class<KubernetesCloud> type() {
            return KubernetesCloud.class;
        }

        @NonNull
        @Override
        public Collection<? extends Tab> createFor(@NonNull KubernetesCloud cloud) {
            if (!Jenkins.get().hasPermission(Jenkins.SYSTEM_READ)) {
                return Set.of();
            }
            return Set.of(new PodTemplatesTab(cloud));
        }
    }
}
