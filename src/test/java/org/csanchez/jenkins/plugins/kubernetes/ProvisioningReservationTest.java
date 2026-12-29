package org.csanchez.jenkins.plugins.kubernetes;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.codahale.metrics.Gauge;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.slaves.Cloud;
import hudson.slaves.CloudProvisioningListener;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.NodeProvisioner.PlannedNode;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MemoryAssert;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ProvisioningReservationTest {
    private final KubernetesCloud cloud = new KubernetesCloud("test");
    private final PodTemplate template = new PodTemplate();
    private Jenkins jenkins;
    private KubernetesProvisioningLimits limits;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        jenkins = rule.jenkins;
        cloud.setContainerCap(2);
        cloud.setServerUrl("https://127.0.0.1:1");
        template.setName("shared");
        template.setLabel("shared");
        cloud.addTemplate(template);
        jenkins.clouds.add(cloud);
        limits = KubernetesProvisioningLimits.get();
    }

    private KubernetesSlave agent(String name) throws Exception {
        return KubernetesSlave.builder()
                .name(name)
                .cloud(cloud)
                .podTemplate(template)
                .computerLauncher(new JNLPLauncher())
                .retentionStrategy(new ReservationSessionTest.NoLaunch())
                .build();
    }

    private void assertCount(int count) {
        assertEquals(count, limits.getGlobalCount(cloud.name));
        assertEquals(count, limits.getPodTemplateCount(template.getId()));
    }

    @Test
    void explicitRegistrationTransfersToAddedAgent() throws Exception {
        var node = agent("manual");
        assertTrue(limits.register(cloud, template, 1));
        jenkins.addNode(node);
        assertCount(1);
        assertEquals(1, gauge(MetricNames.PROVISION_INSTALLED));
        cloud.removeTemplate(template);
        jenkins.removeNode(node);
        assertCount(0);
    }

    @Test
    void deletionCannotConsumeAnotherNodesSlot() throws Exception {
        var first = agent("first");
        var second = agent("second");
        jenkins.addNode(first);
        jenkins.addNode(second);
        assertFalse(limits.register(cloud, template, 1));
        var listener = new KubernetesProvisioningLimits.NodeListenerImpl();
        jenkins.removeNode(first);
        listener.onDeleted(first);
        assertCount(1);
        // The old name can already have been reused by the time a notification arrives.
        var replacement = agent("first");
        jenkins.addNode(replacement);
        listener.onDeleted(first);
        assertCount(2);
        jenkins.clouds.remove(cloud);
        jenkins.removeNode(replacement);
        jenkins.removeNode(second);
        assertCount(0);
    }

    @Test
    void callbackForNodeRemovedBeforeSnapshotLeavesPeerAndPlanAlone() throws Exception {
        var removed = agent("removed");
        jenkins.addNode(agent("peer"));
        var plan = plan(new CompletableFuture<>());
        new KubernetesProvisioningLimits.NodeListenerImpl().onDeleted(removed);
        assertCount(2);
        assertFalse(limits.register(cloud, template, 1));
        plan.spent();
        assertCount(1);
    }

    @Test
    void replacingAnAgentTransfersOnlyItsTemplateQuota() throws Exception {
        var old = agent("shared-name");
        jenkins.addNode(old);
        assertNull(limits.reserve(cloud, template, 2));
        var other = new PodTemplate();
        other.setName("replacement");
        var replacement = KubernetesSlave.builder()
                .name(old.getNodeName())
                .cloud(cloud)
                .podTemplate(other)
                .computerLauncher(new JNLPLauncher())
                .retentionStrategy(new ReservationSessionTest.NoLaunch())
                .build();
        jenkins.addNode(replacement);
        new KubernetesProvisioningLimits.NodeListenerImpl().onDeleted(old);
        assertEquals(1, limits.getGlobalCount(cloud.name));
        assertEquals(0, limits.getPodTemplateCount(template.getId()));
        assertEquals(1, limits.getPodTemplateCount(other.getId()));
        jenkins.removeNode(replacement);
        assertEquals(0, limits.templateCount());
    }

    @Test
    void firstAdmissionWaitsForSnapshotEvenWithConcurrentInitialization() throws Exception {
        cloud.setContainerCap(1);
        jenkins.addNode(agent("existing"));
        var task = new FutureTask<>(() -> limits.register(cloud, template, 1));
        var worker = new Thread(task);
        Queue.withLock(() -> {
            worker.start();
            // The worker has entered initInstance and is waiting for our queue lock.
            await().until(() -> worker.getState() == Thread.State.WAITING || task.isDone());
            assertFalse(limits.register(cloud, template, 1));
        });
        assertFalse(task.get(10, TimeUnit.SECONDS));
        assertCount(1);
    }

    @Test
    void failedStandardBuilderFutureReleasesItsReservation() throws Exception {
        var state = new Cloud.CloudState(jenkins.getLabel("shared"), 0);
        try (var agents = mockStatic(KubernetesSlave.class)) {
            var builder = mock(KubernetesSlave.Builder.class, RETURNS_SELF);
            agents.when(KubernetesSlave::builder).thenReturn(builder);
            when(builder.build()).thenThrow(new IOException("failed to create node"));
            var plans = cloud.provision(state, 1);
            assertEquals(1, plans.size());
            var plan = plans.iterator().next();
            assertCount(1);
            assertInstanceOf(
                    IOException.class,
                    assertThrows(ExecutionException.class, plan.future::get).getCause());
            plan.spent();
            assertCount(0);
        }
    }

    @Test
    void exceptionWhileBuildingSecondPlanRollsBackEntireBatch() throws Exception {
        var state = new Cloud.CloudState(jenkins.getLabel("shared"), 0);
        try (var factory = mockStatic(PlannedNodeBuilderFactory.class)) {
            factory.when(PlannedNodeBuilderFactory::createInstance)
                    .thenReturn(new StandardPlannedNodeBuilder())
                    .thenThrow(new IllegalStateException("second plan"));
            assertTrue(cloud.provision(state, 2).isEmpty());
            factory.verify(PlannedNodeBuilderFactory::createInstance, times(2));
            assertCount(0);
        }
    }

    private PlannedNode plan(CompletableFuture<Node> future) {
        var reservation = limits.reserve(cloud, template, 1);
        assertNotNull(reservation);
        return limits.track(reservation, new PlannedNode("agent", future, 1));
    }

    private void complete(PlannedNode plan, Node node) {
        CloudProvisioningListener.all()
                .get(KubernetesProvisioningLimits.PlanListener.class)
                .onComplete(plan, node);
    }

    @Test
    void successfulHandoffAndEarlyDeletionAreIdempotent() throws Exception {
        var node = agent("agent");
        var plan = plan(CompletableFuture.completedFuture(node));
        complete(plan, node);
        jenkins.addNode(node);
        assertCount(1);
        assertEquals(0, gauge(MetricNames.PROVISION_PENDING));
        var peer = plan(new CompletableFuture<>());
        jenkins.removeNode(node);
        plan.spent();
        assertCount(1);
        assertEquals(1, gauge(MetricNames.PROVISION_PENDING));
        peer.spent();
        assertCount(0);
    }

    private int gauge(String name) {
        var metric = new KubernetesProvisioningLimits.ReservationMetrics()
                .getMetricSet()
                .getMetrics()
                .get(name);
        return ((Number) ((Gauge<?>) metric).getValue()).intValue();
    }

    @Test
    void reconciliationCannotTakeOwnershipBeforeSaveSucceeds() throws Exception {
        var node = spy(agent("save-failure"));
        var plan = plan(CompletableFuture.completedFuture(node));
        complete(plan, node);
        doAnswer(invocation -> {
                    assertSame(node, jenkins.getNode(node.getNodeName()));
                    limits.reconcile();
                    assertEquals(1, gauge(MetricNames.PROVISION_PENDING));
                    assertEquals(0, gauge(MetricNames.PROVISION_INSTALLED));
                    throw new IOException("save failed");
                })
                .when(node)
                .save();
        assertThrows(IOException.class, () -> jenkins.addNode(node));
        assertNull(jenkins.getNode(node.getNodeName()));
        plan.spent();
        assertCount(0);
    }

    @Test
    void successfulPlanStaysChargedUntilNodeRemoval() throws Exception {
        var node = agent("agent");
        var plan = plan(CompletableFuture.completedFuture(node));
        complete(plan, node);
        jenkins.addNode(node);
        plan.spent();
        limits.reconcile();
        assertCount(1);
        assertEquals(1, gauge(MetricNames.PROVISION_INSTALLED));
        assertEquals(0, gauge(MetricNames.PROVISION_PENDING));
        jenkins.removeNode(node);
        assertCount(0);
    }

    @Test
    void failedAddCancellationAndNullResultReleaseOnlyTheirOwnSlots() throws Exception {
        var node = agent("never-added");
        var failedAdd = plan(CompletableFuture.completedFuture(node));
        complete(failedAdd, node);
        var cancelled = plan(new CompletableFuture<>());
        failedAdd.spent();
        failedAdd.spent();
        assertCount(1);
        cancelled.future.cancel(false);
        cancelled.spent();
        plan(CompletableFuture.completedFuture(null)).spent();
        assertCount(0);
    }

    @Test
    void abandonedPlanDoesNotPinItsFutureOrConsumeCapacityForever() {
        var dropped = new WeakReference<>(plan(new CompletableFuture<>()));
        var active = plan(new CompletableFuture<>());
        MemoryAssert.assertGC(dropped, true);
        limits.reconcile();
        assertCount(1);
        active.spent();
        assertCount(0);
    }

    @Test
    void reconciliationPreservesOwnedPlansAndForwardsCustomCleanup() {
        var future = new CompletableFuture<Node>();
        var calls = new AtomicInteger();
        var delegate = new PlannedNode("custom", future, 1) {
            @Override
            public void spent() {
                calls.incrementAndGet();
            }
        };
        var reservation = limits.reserve(cloud, template, 1);
        assertNotNull(reservation);
        var plan = limits.track(reservation, delegate);
        assertSame(future, plan.future);
        assertEquals("custom", plan.displayName);
        limits.reconcile();
        assertCount(1);
        assertEquals(1, gauge(MetricNames.PROVISION_RESERVED));
        plan.spent();
        plan.spent();
        assertEquals(1, calls.get());
        assertCount(0);
    }

    @Test
    void reconcileMissedNodeEventsWithoutDroppingPendingCapacity() throws Exception {
        // A second counter gets the same snapshot but none of the singleton's callbacks.
        var isolated = new KubernetesProvisioningLimits();
        var node = agent("lost-notification");
        jenkins.addNode(node);
        var pending = isolated.reserve(cloud, template, 1);
        assertNotNull(pending);
        jenkins.removeNode(node);
        assertEquals(2, isolated.getGlobalCount(cloud.name));
        isolated.reconcile();
        assertEquals(1, isolated.getGlobalCount(cloud.name));
        jenkins.addNode(agent("new"));
        isolated.reconcile();
        isolated.reconcile();
        assertEquals(2, isolated.getGlobalCount(cloud.name));
        isolated.release(pending);
        assertEquals(1, isolated.getGlobalCount(cloud.name));
    }

    @Test
    void independentCloudsAndShortLivedTemplatesDoNotLeaveKeys() {
        var other = new KubernetesCloud("other");
        template.setInstanceCap(1);
        assertTrue(limits.register(cloud, template, 1));
        assertFalse(limits.register(cloud, template, 1));
        assertTrue(limits.register(other, template, 1));
        limits.unregister(cloud, template, 1);
        limits.unregister(cloud, template, 1);
        assertEquals(1, limits.getGlobalCount(other.name));
        limits.unregister(other, template, 1);
        for (int i = 0; i < 1000; i++) {
            var dynamic = new PodTemplate();
            assertTrue(limits.register(cloud, dynamic, 2));
            limits.unregister(cloud, dynamic, 2);
        }
        assertEquals(0, limits.templateCount());
        assertCount(0);
    }
}
