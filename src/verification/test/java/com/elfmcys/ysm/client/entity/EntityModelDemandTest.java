package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand.Mode;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.*;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import com.elfmcys.ysm.util.UnsafeUtil;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class EntityModelDemandTest {
    private static final BakeProfile PROFILE = new BakeProfile("entity-demand");
    private static final ResourceRequest A = request(PublishedModelId.model(ModelId.parse("fixture/a")));
    private static final ResourceRequest B = request(PublishedModelId.model(ModelId.parse("fixture/b")));
    private static final ResourceRequest C = request(PublishedModelId.model(ModelId.parse("fixture/c")));
    private static final ResourceRequest INTRINSIC = request(PublishedModelId.INTRINSIC_DEFAULT);

    @TempDir
    Path directory;

    @Test
    void localContainerStartsOfflineAtTheRemainingBoundary() throws Exception {
        var local = SelectionCatalogFixture.openModel(directory, CatalogLocation.parse("local:fixture.mxc"));
        try (var representation = local.representation(); var f = new Fixture()) {
            var target = request(PublishedModelId.model(representation.identity().modelId()));
            f.contents.put(target.modelId(), local);
            f.mode = Mode.OFFLINE;
            f.assign(A);
            f.at(0);
            f.assign(target);
            f.at(200);
            f.at(299);
            assertEquals(List.of(new Start(A, Mode.OFFLINE)), f.starts);
            f.at(300);
            assertEquals(List.of(new Start(A, Mode.OFFLINE), new Start(target, Mode.OFFLINE)), f.starts);
        }
    }

    @Test
    void successiveColdChangesSkipIntermediateWorkAndCountFromTheLastRequest() {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            f.assign(B);
            f.at(200);
            f.assign(C);
            f.at(400);
            f.at(899);
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
            f.at(900);
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(C, Mode.ONLINE)), f.starts);
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 700})
    void onlyTheFirstAdmissionAdvancesTheBase(long requestAt) {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            if (requestAt == 700)
                f.at(500);
            f.assign(B);
            f.at(requestAt);
            if (requestAt == 1) {
                f.at(699);
                assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
                f.at(700);
            }
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(B, Mode.ONLINE)), f.starts);
            f.assign(C);
            f.at(702);
            f.at(1399);
            assertEquals(2, f.starts.size());
            f.at(1400);
            assertEquals(new Start(C, Mode.ONLINE), f.starts.get(2));
        }
    }

    @Test
    void aReadyHitAdmitsBeforeTheWindowAndTheInstallDoesNotRecountIt() throws Exception {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            f.assign(B);
            f.at(200);
            f.publishReady(B);
            f.at(350);
            assertTrue(f.scope.hasUnfinishedWork());
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
            f.now = 450;
            f.installInFrame();
            f.assign(C);
            f.at(500);
            f.at(1049);
            assertEquals(1, f.starts.size());
            f.at(1050);
            assertEquals(new Start(C, Mode.ONLINE), f.starts.get(1));
        }
    }

    @Test
    void aReadyLookupFailureDoesNotAdvanceTheBaseWhenTheWindowExpires() {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            var failure = new IllegalArgumentException("Missing render target");
            f.lookupFailures.put(B, failure);
            f.assign(B);
            f.at(200);
            f.at(700);
            assertSame(failure, f.scope.failure());
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);

            f.assign(C);
            f.at(800);
            f.at(899);
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
            f.at(900);
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(C, Mode.ONLINE)), f.starts);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFrameInstallationBetweenDemandTicksIsTheBaseForTheNextColdTarget(boolean previousDemand) throws Exception {
        try (var f = new Fixture()) {
            if (previousDemand) {
                f.assign(A);
                f.at(0);
            }
            f.publishReady(B);
            f.assign(B);
            f.now = 900;
            f.installInFrame();
            if (previousDemand)
                assertTrue(f.pending.get(A).closed);
            f.assign(C);
            f.at(905);
            f.at(1599);
            assertEquals(previousDemand ? List.of(new Start(A, Mode.ONLINE)) : List.of(), f.starts);
            f.at(1600);
            assertEquals(new Start(C, Mode.ONLINE), f.starts.get(f.starts.size() - 1));
        }
    }

    @Test
    void differentWorldEntitiesKeepIndependentBases() {
        try (var early = new Fixture(); var late = new Fixture()) {
            early.assign(A);
            early.at(0);
            late.assign(A);
            late.at(400);
            early.assign(B);
            late.assign(B);
            early.at(500);
            late.at(500);
            early.at(700);
            late.at(700);
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(B, Mode.ONLINE)), early.starts);
            assertEquals(List.of(new Start(A, Mode.ONLINE)), late.starts);
            late.at(1100);
            assertEquals(early.starts, late.starts);
        }
    }

    @Test
    void changingTextureStartsACooldownEvenWhenTheSelectionOperationSurvives() {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            var next =
                new ResourceRequest(A.modelId(), A.targetId(), "other", PROFILE, A.expressionBinding(), A.purpose());
            f.request = next;
            f.at(100);
            f.at(699);
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
            f.at(700);
            assertEquals(new Start(next, Mode.ONLINE), f.starts.get(1));
        }
    }

    @Test
    void sameTargetOperationChangeKeepsTheInFlightLeaseAndOriginalWindow() {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            var original = f.pending.get(A);
            f.assign(A);
            f.at(400);
            assertSame(original, f.pending.get(A));
            assertFalse(original.closed);
            assertEquals(List.of(new Start(A, Mode.ONLINE)), f.starts);
            f.assign(B);
            f.at(700);
            assertEquals(new Start(B, Mode.ONLINE), f.starts.get(1));
        }
    }

    @ParameterizedTest
    @CsvSource({"BACKGROUND,false", "BACKGROUND,true", "LOCAL_PLAYER,true"})
    void aSameTargetOperationCanRetryATerminalResourceFailure(WorkPriority priority, boolean observed) {
        try (var f = new Fixture(priority, true)) {
            f.assign(A);
            f.at(0);
            var old = f.pending.get(A);
            var failure = new IllegalStateException("transient failure");
            old.outcome = new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.TRANSIENT, failure));
            if (observed) {
                f.at(20);
                assertSame(failure, f.scope.failure());
            }
            f.assign(A);
            f.at(100);
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(A, Mode.ONLINE)), f.starts);
            assertTrue(old.closed);
            assertNull(f.scope.failure());
        }
    }

    @Test
    void absentAndIntrinsicAssignmentsPreserveTheLastOrdinaryBase() {
        try (var f = new Fixture()) {
            f.assign(A);
            f.at(0);
            f.assign(null);
            f.at(100);
            assertTrue(f.pending.get(A).closed);
            f.assign(INTRINSIC);
            f.at(150);
            f.assign(B);
            f.at(200);
            f.at(699);
            assertEquals(List.of(new Start(A, Mode.ONLINE), new Start(INTRINSIC, Mode.ONLINE)), f.starts);
            f.at(700);
            assertEquals(new Start(B, Mode.ONLINE), f.starts.get(2));
        }
    }

    @ParameterizedTest
    @CsvSource({"LOCAL_PLAYER,true", "BACKGROUND,false"})
    void localPlayerAndGuiScopesKeepTheirInputMode(WorkPriority priority, boolean world) {
        try (var f = new Fixture(priority, world)) {
            f.assign(A);
            f.at(0);
            f.assign(B);
            f.at(1);
            assertEquals(List.of(new Start(f.withPurpose(A), Mode.ONLINE), new Start(f.withPurpose(B), Mode.ONLINE)),
                f.starts);
        }
    }

    private static ResourceRequest request(PublishedModelId identity) {
        return new ResourceRequest(identity, "player", "main", PROFILE, ExpressionBinding.standalone(),
            ModelResourcePurpose.FULL);
    }

    private record Start(ResourceRequest request, Mode mode) {
    }

    private static final class Fixture
        implements ClientDemandCoordinator.Resources, ClientDemandCoordinator.Installation, AutoCloseable {
        private final List<Start> starts = new ArrayList<>();
        private final Map<ResourceRequest, Lease> pending = new HashMap<>();
        private final Map<PublishedModelId, ModelContent> contents = new HashMap<>();
        private final Map<ResourceRequest, ModelRenderTarget> ready = new HashMap<>();
        private final Map<ResourceRequest, RuntimeException> lookupFailures = new HashMap<>();
        private final ModelResourcePurpose purpose;
        private final ClientDemandCoordinator coordinator;
        private final EntityModelDemand scope;
        private ResourceRequest request;
        private Object operation;
        private ResourceRequest installed;
        private Object installedOperation;
        private Lease installedLease;
        private Mode mode = Mode.ONLINE;
        private long now;

        Fixture() {
            this(WorkPriority.BACKGROUND, true);
        }

        Fixture(WorkPriority priority, boolean world) {
            purpose = world ? ModelResourcePurpose.FULL : ModelResourcePurpose.GUI;
            coordinator = new ClientDemandCoordinator(() -> now, this, () -> false);
            scope = coordinator.register(this, priority);
            if (world)
                scope.useWorldInstallation();
            else
                scope.useFrameInstallation();
        }

        ResourceRequest withPurpose(ResourceRequest request) {
            return new ResourceRequest(request.modelId(), request.targetId(), request.requestedTexture(), PROFILE,
                ExpressionBinding.standalone(), purpose);
        }

        void assign(ResourceRequest next) {
            request = next == null ? null : withPurpose(next);
            operation = new Object();
        }

        void at(long time) {
            now = time;
            coordinator.tick();
        }

        void publishReady(ResourceRequest request) throws InstantiationException {
            ready.put(request, (ModelRenderTarget)UnsafeUtil.getUnsafe().allocateInstance(ModelRenderTarget.class));
        }

        void installInFrame() {
            if (installedLease != null)
                installedLease.close();
            installed = request;
            installedOperation = operation;
            installedLease = (Lease)findReady(installed).orElseThrow();
            try (var effects = FrameEffects.open()) {
                var content = content(installed.modelId());
                FrameEffects.publish(() -> scope.observeWorldInstallation(installed, content, installedOperation));
            }
        }

        @Override
        public ClientDemandCoordinator.Assignment assignment() {
            return new ClientDemandCoordinator.Assignment(request, null, mode, true, operation);
        }

        @Override
        public boolean hasInstallation() {
            return installedLease != null;
        }

        @Override
        public boolean matches(ResourceRequest request, boolean full) {
            return request.equals(installed) && operation == installedOperation;
        }

        @Override
        public Throwable failure(ResourceRequest request) {
            return null;
        }

        @Override
        public ClientDemandCoordinator.InstallationResult install(ResourceRequest request, ResourceLease lease,
            boolean fallback, boolean full) {
            throw new AssertionError("Frame-managed receivers install at frame handoff");
        }

        @Override
        public ModelContent content(PublishedModelId id) {
            return contents.computeIfAbsent(id, ignored -> new ModelContent() {
                public ModelRepresentation representation() {
                    throw new AssertionError("Demand only needs the published content identity");
                }

                public ChunkDataSource chunks() {
                    throw new AssertionError("Demand delegates chunk access");
                }
            });
        }

        @Override
        public ModelContent content(ModelId id) {
            return content(PublishedModelId.model(id));
        }

        @Override
        public ResourceRequest resourceRequest(ModelId id, String target, String texture, ModelResourcePurpose purpose,
            Class<?> subject) {
            throw new AssertionError("The endpoint owns its resolved request");
        }

        @Override
        public ResourceRequest defaultResourceRequest(String target, ModelResourcePurpose purpose, Class<?> subject) {
            throw new AssertionError("The endpoint owns its fallback request");
        }

        @Override
        public void reportActiveModelUse(ResourceRequest request) {}

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {}

        @Override
        public boolean permitsAcquisition(ResourceRequest request) {
            return true;
        }

        @Override
        public Optional<ResourceLease> findReady(ResourceRequest request) {
            var failure = lookupFailures.get(request);
            if (failure != null)
                throw failure;
            var target = ready.get(request);
            return target == null ? Optional.empty() : Optional.of(new Lease(request, new AcquireResult.Ready(target)));
        }

        @Override
        public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
            return start(request, Mode.OFFLINE);
        }

        @Override
        public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
            return start(request, Mode.ONLINE);
        }

        private Lease start(ResourceRequest request, Mode mode) {
            starts.add(new Start(request, mode));
            var lease = new Lease(request, new AcquireResult.Pending());
            pending.put(request, lease);
            return lease;
        }

        @Override
        public void close() {
            coordinator.close();
            if (installedLease != null)
                installedLease.close();
        }
    }

    private static final class Lease implements ResourceLease {
        private final ResourceRequest request;
        private AcquireResult outcome;
        private boolean closed;

        Lease(ResourceRequest request, AcquireResult outcome) {
            this.request = request;
            this.outcome = outcome;
        }

        public ModelResourcePurpose purpose() {
            return request.purpose();
        }

        public AcquireResult poll() {
            assertFalse(closed);
            return outcome;
        }

        public boolean isCurrent(ResourceRequest request) {
            return !closed && this.request.equals(request);
        }

        public void cancelPending() {
            close();
        }

        public void close() {
            closed = true;
        }
    }
}
