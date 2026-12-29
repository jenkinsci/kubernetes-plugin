package org.csanchez.jenkins.plugins.kubernetes;

import com.codahale.metrics.Gauge;
import com.codahale.metrics.MetricSet;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.Node;
import hudson.model.PeriodicWork;
import hudson.model.Queue;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.NodeProvisioner.PlannedNode;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import jenkins.metrics.api.MetricProvider;
import jenkins.metrics.api.Metrics;
import jenkins.model.Jenkins;
import jenkins.model.NodeListener;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** Counts pending plans and installed agents exactly once, including offline agents. */
@Extension
public final class KubernetesProvisioningLimits {
    private static final Logger LOGGER = Logger.getLogger(KubernetesProvisioningLimits.class.getName());

    private record Template(String cloud, String id) {}

    private record Usage(Template template, int executors) {
        static Usage of(KubernetesSlave agent) {
            return new Usage(new Template(agent.getCloudName(), agent.getTemplateId()), agent.getNumExecutors());
        }
    }

    // Guarded by this. Keep only scalar data, never the node, template, build or Future.
    private final Map<String, Usage> nodes = new HashMap<>();
    private final Set<Reservation> pending = new HashSet<>();
    private final Map<Usage, Integer> manual = new HashMap<>();
    private final Map<String, Integer> cloudCounts = new HashMap<>();
    private final Map<Template, Integer> podTemplateCounts = new HashMap<>();
    private volatile boolean initialized;

    public static KubernetesProvisioningLimits get() {
        return ExtensionList.lookupSingleton(KubernetesProvisioningLimits.class);
    }

    private void initInstance() {
        if (initialized) {
            return;
        }
        // Always take the queue lock first (JENKINS-75827). Other callers must wait for
        // the completed snapshot, not merely for the first caller to start scanning.
        Queue.withLock(() -> {
            synchronized (this) {
                if (!initialized) {
                    var snapshot = new HashMap<String, Usage>();
                    for (var node : Jenkins.get().getNodes()) {
                        if (node instanceof KubernetesSlave agent) {
                            snapshot.put(agent.getNodeName(), Usage.of(agent));
                        }
                    }
                    nodes.putAll(snapshot);
                    snapshot.values().forEach(usage -> adjust(usage, 1));
                    initialized = true;
                }
            }
        });
    }

    private static <K> void adjust(Map<K, Integer> counts, K key, int delta) {
        counts.merge(key, delta, (a, b) -> a + b == 0 ? null : a + b);
    }

    private void adjust(Usage usage, int sign) {
        int delta = sign * usage.executors;
        adjust(cloudCounts, usage.template.cloud, delta);
        adjust(podTemplateCounts, usage.template, delta);
    }

    private boolean admit(Usage usage, int cloudCap, int templateCap) {
        if (usage.executors <= 0) {
            throw new IllegalArgumentException("Expected a positive executor count");
        }
        if ((long) getGlobalCount(usage.template.cloud) + usage.executors > cloudCap) {
            LOGGER.finest(() -> "Global limit reached for " + usage.template.cloud + ": " + cloudCap);
            Metrics.metricRegistry().counter(MetricNames.REACHED_GLOBAL_CAP).inc();
            return false;
        }
        if ((long) podTemplateCounts.getOrDefault(usage.template, 0) + usage.executors > templateCap) {
            LOGGER.finest(() -> "Template limit reached for " + usage.template + ": " + templateCap);
            Metrics.metricRegistry().counter(MetricNames.REACHED_POD_CAP).inc();
            return false;
        }
        adjust(usage, 1);
        return true;
    }

    /** Explicit register/unregister pairs must not consume another plan's or node's reservation. */
    public boolean register(@NonNull KubernetesCloud cloud, @NonNull PodTemplate podTemplate, int numExecutors) {
        initInstance();
        var usage = new Usage(new Template(cloud.name, podTemplate.getId()), numExecutors);
        synchronized (this) {
            if (!admit(usage, cloud.getContainerCap(), podTemplate.getInstanceCap())) {
                return false;
            }
            manual.merge(usage, 1, Integer::sum);
            return true;
        }
    }

    public synchronized void unregister(
            @NonNull KubernetesCloud cloud, @NonNull PodTemplate podTemplate, int numExecutors) {
        var usage = new Usage(new Template(cloud.name, podTemplate.getId()), numExecutors);
        releaseManual(usage);
    }

    private void releaseManual(Usage usage) {
        if (manual.containsKey(usage)) {
            adjust(manual, usage, -1);
            adjust(usage, -1);
        }
    }

    @CheckForNull
    Reservation reserve(KubernetesCloud cloud, PodTemplate template, int executors) {
        initInstance();
        var usage = new Usage(new Template(cloud.name, template.getId()), executors);
        synchronized (this) {
            if (!admit(usage, cloud.getContainerCap(), template.getInstanceCap())) {
                return null;
            }
            var reservation = new Reservation(usage);
            pending.add(reservation);
            return reservation;
        }
    }

    static final class Reservation {
        final Usage usage;
        final long created = System.nanoTime();
        private WeakReference<PlannedNode> plan;

        private Reservation(Usage usage) {
            this.usage = usage;
        }
    }

    synchronized PlannedNode track(Reservation reservation, PlannedNode plan) {
        var tracked = new ReservedPlan(plan, reservation);
        reservation.plan = new WeakReference<>(tracked);
        return tracked;
    }

    synchronized void release(Reservation reservation) {
        if (pending.remove(reservation)) {
            adjust(reservation.usage, -1);
        }
    }

    // Jenkins calls spent in a finally block, including cancellation, null results,
    // failed Futures and failed addNode calls. Preserve the builder's own callback.
    private final class ReservedPlan extends PlannedNode {
        private final PlannedNode delegate;
        private final Reservation reservation;
        private final AtomicBoolean finished = new AtomicBoolean();
        private volatile String nodeName;

        ReservedPlan(PlannedNode delegate, Reservation reservation) {
            super(delegate.displayName, delegate.future, delegate.numExecutors);
            this.delegate = delegate;
            this.reservation = reservation;
        }

        @Override
        public void spent() {
            if (finished.compareAndSet(false, true)) {
                try {
                    synchronized (KubernetesProvisioningLimits.this) {
                        release(reservation);
                        // Covers a missed creation notification or a failed save which
                        // restored the previous node without firing onDeleted.
                        if (nodeName != null) {
                            refresh(nodeName, null);
                        }
                    }
                } finally {
                    delegate.spent();
                }
            }
        }
    }

    @Extension
    public static final class PlanListener extends CloudProvisioningListener {
        @Override
        public void onComplete(PlannedNode plan, Node node) {
            // Before addNode. An unsuccessful add never transfers ownership.
            if (plan instanceof ReservedPlan reserved && node instanceof KubernetesSlave agent) {
                reserved.nodeName = agent.getNodeName();
                agent.provisioningReservation = reserved.reservation;
            }
        }
    }

    // Jenkins fires notifications outside the queue lock. The current registry entry
    // is authoritative even if a name has been reused or callbacks arrive out of order.
    private synchronized boolean refresh(String name, @CheckForNull Node added) {
        if (!initialized) {
            return false;
        }
        Usage old = nodes.get(name);
        if (Jenkins.get().getNode(name) instanceof KubernetesSlave agent) {
            var usage = Usage.of(agent);
            var reservation = agent.provisioningReservation;
            if (reservation != null) {
                // addNode makes the node visible before saving it. Only its own
                // successful add/update callback may take over an in-flight slot.
                if (added != agent && pending.contains(reservation)) {
                    return false;
                }
                release(reservation);
                agent.provisioningReservation = null;
            } else if (old == null && added == agent) {
                // Compatibility for callers using register() followed by addNode().
                releaseManual(usage);
            }
            if (usage.equals(old)) {
                return false;
            }
            nodes.put(name, usage);
            adjust(usage, 1);
        } else {
            nodes.remove(name);
        }
        if (old != null) {
            adjust(old, -1);
        }
        return old != null || nodes.containsKey(name);
    }

    @Extension
    public static class NodeListenerImpl extends NodeListener {
        @Override
        protected void onCreated(@NonNull Node node) {
            if (node instanceof KubernetesSlave) {
                get().refresh(node.getNodeName(), node);
            }
        }

        @Override
        protected void onUpdated(@NonNull Node old, @NonNull Node node) {
            if (old instanceof KubernetesSlave || node instanceof KubernetesSlave) {
                var limits = get();
                limits.refresh(old.getNodeName(), node);
                if (!old.getNodeName().equals(node.getNodeName())) {
                    limits.refresh(node.getNodeName(), node);
                }
            }
        }

        @Override
        protected void onDeleted(@NonNull Node node) {
            if (node instanceof KubernetesSlave) {
                get().refresh(node.getNodeName(), null);
            }
        }
    }

    @Restricted(NoExternalUse.class)
    synchronized int getGlobalCount(String cloudName) {
        return cloudCounts.getOrDefault(cloudName, 0);
    }

    @Restricted(NoExternalUse.class)
    synchronized int getPodTemplateCount(String id) {
        return podTemplateCounts.entrySet().stream()
                .filter(entry -> entry.getKey().id.equals(id))
                .mapToInt(Map.Entry::getValue)
                .sum();
    }

    synchronized int templateCount() {
        return podTemplateCounts.size();
    }

    // Recover from missing node notifications and plans discarded by a strategy.
    // A slow plan remains charged for as long as its owner can still submit it.
    void reconcile() {
        if (!initialized) {
            return;
        }
        var names = new HashSet<String>();
        for (var node : Jenkins.get().getNodes()) {
            if (node instanceof KubernetesSlave) {
                names.add(node.getNodeName());
            }
        }
        int repaired = 0;
        synchronized (this) {
            names.addAll(nodes.keySet());
            for (var reservation : new HashSet<>(pending)) {
                if (reservation.plan != null && reservation.plan.refersTo(null)) {
                    release(reservation);
                    repaired++;
                }
            }
        }
        for (String name : names) {
            if (refresh(name, null)) {
                repaired++;
            }
        }
        if (repaired > 0) {
            LOGGER.fine("Reconciled " + repaired + " Kubernetes reservations");
            Metrics.metricRegistry().counter(MetricNames.PROVISION_REPAIRED).inc(repaired);
        }
    }

    @Extension
    public static final class Reconciliation extends PeriodicWork {
        @Override
        public long getRecurrencePeriod() {
            return MIN;
        }

        @Override
        protected void doRun() {
            get().reconcile();
        }
    }

    private synchronized int reservedExecutors() {
        return cloudCounts.values().stream().mapToInt(Integer::intValue).sum();
    }

    private synchronized int installedExecutors() {
        return nodes.values().stream().mapToInt(Usage::executors).sum();
    }

    private synchronized int pendingExecutors() {
        return pending.stream().mapToInt(r -> r.usage.executors).sum();
    }

    private synchronized long oldestPendingSeconds() {
        long now = System.nanoTime();
        return TimeUnit.NANOSECONDS.toSeconds(
                pending.stream().mapToLong(r -> now - r.created).max().orElse(0));
    }

    @Extension
    public static final class ReservationMetrics extends MetricProvider {
        @Override
        public MetricSet getMetricSet() {
            return metrics(
                    metric(MetricNames.PROVISION_RESERVED, (Gauge<Integer>) () -> get().reservedExecutors()),
                    metric(MetricNames.PROVISION_INSTALLED, (Gauge<Integer>) () -> get().installedExecutors()),
                    metric(MetricNames.PROVISION_PENDING, (Gauge<Integer>) () -> get().pendingExecutors()),
                    metric(MetricNames.PROVISION_OLDEST, (Gauge<Long>) () -> get().oldestPendingSeconds()));
        }
    }
}
