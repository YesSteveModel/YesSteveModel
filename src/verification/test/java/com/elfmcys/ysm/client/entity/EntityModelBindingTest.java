package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.TestExpressionModules;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.InvocationProvenance;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteRuntimePermissions;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.util.UnsafeUtil;
import dev.semaweave.RoamingRole;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityModelBindingTest {
    private static final BakeProfile PROFILE = new BakeProfile("test");
    private static final ExpressionHost HOST = ExpressionHost.create(HostAvailability.none());

    @org.junit.jupiter.api.AfterEach
    void clearDemandDrivers() {
        DemandFixtures.clear();
    }

    @Test
    void matchingResourceDoesNotCompleteAnotherAuthorityApplication() throws Exception {
        var modelId = hash(90);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        try (var binding = new EntityModelBinding(models)) {
            binding.updateModelHash(modelId, "player", "main");
            var firstApplication = new Object();
            binding.select(modelId, "player", "main", firstApplication);
            var request = models.resourceRequest(modelId, "player", "main");
            var first = FakeLease.ready(modelId, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                DemandFixtures.accept(binding, request, first, false, false, EntityModelBindingTest::holder));
            assertTrue(binding.installedForSelection(firstApplication));
            var nextApplication = new Object();
            binding.select(modelId, "player", "main", nextApplication);
            assertFalse(binding.installedForSelection(nextApplication));
            assertFalse(binding.matches(request, false));
            assertSame(first, binding.resourceHolder().lease());
            assertTrue(first.poll() instanceof AcquireResult.Ready);
            var next = FakeLease.ready(modelId, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                DemandFixtures.accept(binding, request, next, false, false, EntityModelBindingTest::holder));
            assertTrue(binding.installedForSelection(nextApplication));
            assertFalse(binding.installedForSelection(firstApplication));
            assertEquals(1, first.closes.get());
        }
    }

    @Test
    void worldBindingCommitsItsAdmittedLeaseBeforeTheFramePublishesDeliveryAndRelease() throws Exception {
        var a = hash(120);
        var b = hash(121);
        var models = new FakeModelAccess();
        var firstContent = content(a);
        var nextContent = content(b);
        var first = FakeLease.ready(a, target());
        var next = FakeLease.ready(b, target());
        var firstOperation = new Object();
        var nextOperation = new Object();
        var trace = RuntimeTrace.client().context();
        var effects = new ArrayList<String>();
        first.onClose = () -> effects.add("release A");
        try (var binding = new EntityModelBinding(models)) {
            binding.select(a, "player", "", firstOperation);
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                binding.acceptWorld(models.resourceRequest(a, "player", ""), first, firstContent, firstOperation, false,
                    (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true), trace, 0, false, () -> {
                    }));
            binding.select(b, "player", "", nextOperation);
            try (var frame = FrameEffects.open()) {
                next.current = request -> false;
                assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                    binding.acceptWorld(models.resourceRequest(b, "player", ""), next, nextContent, nextOperation,
                        false, (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true), trace, 0, false,
                        () -> FrameEffects.publish(() -> effects.add("deliver B"))));
                assertSame(next, binding.resourceHolder().lease());
                assertSame(nextContent, binding.installedContent());
                assertEquals(0, next.currentQueries);
                assertTrue(effects.isEmpty());
            }
            assertEquals(List.of("deliver B", "release A"), effects);
        }
        assertEquals(1, next.closes.get());
    }

    @Test
    void denialFollowedByOmissionSealsTheRetainedHolderUntilTheOwnerReleasesIt() throws Exception {
        var a = hash(120);
        var b = hash(121);
        var contentA = content(a);
        var contentB = content(b);
        var allowedA =
            new PublicationEntry(new ModelFileIdentity(a, Hash256.parse(a.toString().substring("hash:".length()))),
                new HierarchyPath("local:a"), CatalogAccess.AUTHORIZED, true);
        var deniedA = new PublicationEntry(allowedA.identity(), allowedA.path(), allowedA.access(), false);
        var allowedB =
            new PublicationEntry(new ModelFileIdentity(b, Hash256.parse(b.toString().substring("hash:".length()))),
                new HierarchyPath("local:b"), CatalogAccess.AUTHORIZED, true);
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
        session.commitAcceptedSession();
        session.publishFull(new RemotePublicationSnapshot(List.of(allowedA, allowedB), Set.of(), List.of(), Map.of()));
        var models = new FakeModelAccess();
        models.worldSession = session;
        var trace = RuntimeTrace.client().context();
        var first = FakeLease.ready(a, target());
        try (var binding = new EntityModelBinding(models); var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle(runtime, () -> {
                binding.releaseRenderTarget();
                binding.syncWorldUse(false);
            }, failure -> {
                throw new AssertionError(failure);
            });
            binding.updateModelHash(a);
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                binding.acceptWorld(models.resourceRequest(a, "player", ""), first, contentA,
                    binding.selectionOperation(), false,
                    (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true), trace, 0, false,
                    () -> binding.syncWorldUse(false)));
            binding.updateModelHash(b);
            binding.syncWorldUse(false);
            lifecycle.inDraw(() -> {
                session.publishPublication(
                    new RemotePublicationSnapshot(List.of(deniedA, allowedB), Set.of(), List.of(), Map.of()));
                session.publishPublication(
                    new RemotePublicationSnapshot(List.of(allowedB), Set.of(), List.of(), Map.of()));
                assertTrue(binding.worldUseDenied(false));
                assertFalse(binding.permitsCurrentUse());
                lifecycle.endUse();
                assertTrue(lifecycle.isEndingUse());
                assertSame(first, binding.resourceHolder().lease());
                assertEquals(0, first.closes.get());
                return null;
            });
            assertEquals(1, first.closes.get());
            assertFalse(binding.worldUseDenied(false));

            var replacement = FakeLease.ready(b, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                binding.acceptWorld(models.resourceRequest(b, "player", ""), replacement, contentB,
                    binding.selectionOperation(), false,
                    (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true), trace, 0, false,
                    () -> binding.syncWorldUse(false)));
            assertTrue(binding.permitsCurrentUse());
        } finally {
            session.close();
        }
    }

    @Test
    void declineDenialEndsAnInstalledUseEvenWhenTheNextPermissionViewOmitsIt() throws Exception {
        var model = hash(122);
        var session = new ClientModelSession(SessionMode.LOCAL, true, CatalogSnapshot::empty);
        assertFalse(session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false).orElseThrow().accepted());
        assertTrue(session.applyRuntimePermissions(new RemoteRuntimePermissions(true, Map.of(model, true), Set.of())));
        var models = new FakeModelAccess();
        models.worldSession = session;
        var installedLease = FakeLease.ready(model, target());
        try (var binding = new EntityModelBinding(models); var runtime = new EntityExpressionRuntime();
            var local = new EntityModelBinding(models)) {
            var lifecycle = new EntityExecutionLifecycle(runtime, () -> {
                binding.releaseRenderTarget();
                binding.syncWorldUse(true);
            }, failure -> {
                throw new AssertionError(failure);
            });
            binding.updateModelHash(model);
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                binding.acceptWorld(models.resourceRequest(model, "player", ""), installedLease, content(model),
                    binding.selectionOperation(), false,
                    (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true),
                    RuntimeTrace.client().context(), 0, false, () -> binding.syncWorldUse(true)));
            assertFalse(binding.worldUseDenied(true));

            local.updateModelHash(model);
            var localLease = FakeLease.ready(model, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                local.acceptWorld(models.resourceRequest(model, "player", ""), localLease, content(model),
                    local.selectionOperation(), false,
                    (lease, fallback) -> new AnimatableEntity.ResourceHolder(lease, true),
                    RuntimeTrace.client().context(), 0, false, () -> local.syncWorldUse(false)));
            local.updateModelHash(hash(123));
            local.syncWorldUse(false);
            assertSame(installedLease, binding.resourceHolder().lease());

            lifecycle.inDraw(() -> {
                assertTrue(session
                    .applyRuntimePermissions(new RemoteRuntimePermissions(false, Map.of(model, false), Set.of())));
                assertEquals(ClientModelSession.RuntimePermission.DENIED, session.worldRuntimePermission(model, true));
                assertTrue(
                    session.applyRuntimePermissions(new RemoteRuntimePermissions(false, Map.of(), Set.of(model))));
                assertEquals(ClientModelSession.RuntimePermission.ABSENT, session.worldRuntimePermission(model, true));

                assertTrue(binding.worldUseDenied(true),
                    "A committed refusal must end the existing server-assigned use");
                assertFalse(binding.permitsCurrentUse());
                assertFalse(local.worldUseDenied(false));
                assertTrue(local.permitsCurrentUse());
                lifecycle.endUse();
                assertSame(installedLease, binding.resourceHolder().lease());
                assertEquals(0, installedLease.closes.get());
                return null;
            });
            assertEquals(1, installedLease.closes.get());
            session.failProtocol();
            assertFalse(local.worldUseDenied(false));
            assertSame(localLease, local.resourceHolder().lease());
            assertEquals(0, localLease.closes.get());
        } finally {
            session.close();
        }
    }

    @Test
    void memoryFailurePreservesTheOldInstallationWithoutPermanentFailureMemory() throws Exception {
        var firstId = hash(116);
        var secondId = hash(117);
        var models = new FakeModelAccess();
        models.contents.put(firstId, content(firstId));
        models.contents.put(secondId, content(secondId));
        var first = FakeLease.ready(firstId, target());
        models.leases.add(first);
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        var old = binding.resourceHolder();
        var request = models.resourceRequest(secondId, "player", "candidate");
        binding.updateModelHash(secondId, "player", "candidate");
        var rejected = FakeLease.ready(secondId, target());
        var memory = new OutOfMemoryError("injected");
        var cleanupCalls = new AtomicInteger();
        rejected.onClose = () -> {
            cleanupCalls.incrementAndGet();
        };
        assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED,
            DemandFixtures.accept(binding, request, rejected, false, false, (lease, fallback) -> {
                throw memory;
            }));
        assertSame(old, binding.resourceHolder());
        assertNull(binding.failure(request));
        assertEquals(1, cleanupCalls.get());
        var next = FakeLease.ready(secondId, target());
        assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
            DemandFixtures.accept(binding, request, next, false, false, EntityModelBindingTest::holder));
        DemandFixtures.close(binding);
    }

    @Test
    void memoryFailureOfTheRequiredDefaultStillPropagates() throws Exception {
        var models = new FakeModelAccess();
        models.contents.put(models.defaultId, content(models.defaultId));
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(null, "player", "candidate");
        var request = models.defaultResourceRequest("player");
        var lease = FakeLease.ready(models.defaultId, target());
        var memory = new OutOfMemoryError("injected required default");
        assertSame(memory, assertThrows(OutOfMemoryError.class,
            () -> DemandFixtures.accept(binding, request, lease, false, false, (owned, fallback) -> {
                throw memory;
            })));
        assertEquals(1, lease.closes.get());
        assertNull(binding.resourceHolder());
        DemandFixtures.close(binding);
    }

    @Test
    void guiInstallationRequiresAnIndependentFullReplacement() throws Exception {
        var modelId = hash(91);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(modelId);
        var request = models.resourceRequest(modelId, "player", "default", ModelResourcePurpose.GUI, null);
        var minimal = FakeLease.ready(modelId, target());
        minimal.purpose = ModelResourcePurpose.GUI;
        assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
            DemandFixtures.accept(binding, request, minimal, false, false, EntityModelBindingTest::holder));
        assertTrue(binding.matches(request, false));
        assertFalse(binding.matches(request, true));

        var fullRequest = models.resourceRequest(modelId, "player", "default", ModelResourcePurpose.FULL, null);
        var invalidUpgrade = FakeLease.ready(modelId, target());
        invalidUpgrade.purpose = ModelResourcePurpose.GUI;
        assertEquals(ClientDemandCoordinator.InstallationResult.STALE,
            DemandFixtures.accept(binding, fullRequest, invalidUpgrade, false, true, EntityModelBindingTest::holder));
        assertEquals(1, invalidUpgrade.closes.get());
        assertSame(minimal, binding.resourceHolder().lease());

        var full = FakeLease.ready(modelId, target());
        assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
            DemandFixtures.accept(binding, fullRequest, full, false, true, EntityModelBindingTest::holder));
        assertTrue(binding.matches(fullRequest, true));
        assertFalse(binding.matches(request, false));
        assertEquals(1, minimal.closes.get());
        binding.close();
        assertEquals(1, full.closes.get());
    }

    @Test
    void failedReplacementInstallationKeepsThePreviousHolderAndCause() throws Exception {
        var firstId = hash(92);
        var secondId = hash(93);
        var models = new FakeModelAccess();
        models.contents.put(firstId, content(firstId));
        models.contents.put(secondId, content(secondId));
        var first = FakeLease.ready(firstId, target());
        var rejected = FakeLease.ready(secondId, target());
        models.leases.add(first);
        models.leases.add(rejected);
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        var old = binding.resourceHolder();
        var failure = new IllegalArgumentException("subject rejected");
        binding.updateModelHash(secondId);
        DemandFixtures.drive(binding, "player", "default", null, (lease, fallback) -> {
            throw failure;
        });
        assertSame(old, binding.resourceHolder());
        assertSame(failure, binding.failure());
        assertEquals(AnimatableEntity.InstallationRelation.RETAINED, binding.relation("player", "default"));
        assertEquals(1, rejected.closes.get());
        assertEquals(0, first.closes.get());
        DemandFixtures.close(binding);
        assertEquals(1, first.closes.get());
    }

    @Test
    void privateConstructionFailurePreservesTheOriginalWhenLeaseCleanupFails() throws Exception {
        var modelId = hash(96);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var binding = new EntityModelBinding(models);
        var request = models.resourceRequest(modelId, "player", "candidate");
        var lease = FakeLease.ready(modelId, target());
        var original = new IllegalStateException("constructor failed");
        var cleanup = new IllegalStateException("lease cleanup failed");
        lease.onClose = () -> {
            throw cleanup;
        };
        binding.updateModelHash(modelId, "player", "candidate");
        assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED,
            DemandFixtures.accept(binding, request, lease, false, false, (candidate, fallback) -> {
                throw original;
            }));
        assertSame(original, binding.failure(request));
        assertArrayEquals(new Throwable[] {cleanup}, original.getSuppressed());
        assertNull(binding.resourceHolder());
    }

    @Test
    void sharedActivationFailureKeepsBothRequestIdentitiesAfterTheOldInstallationCloses() throws Exception {
        var modelId = hash(96);
        var identity = new ModelFileIdentity(modelId, Hash256.parse(hash(97).toString().substring(5)));
        var representation = (ModelRepresentation)UnsafeUtil.getUnsafe().allocateInstance(ModelRepresentation.class);
        var identityField = ModelRepresentation.class.getDeclaredField("identity");
        identityField.setAccessible(true);
        identityField.set(representation, identity);
        var models = new FakeModelAccess();
        models.contents.put(modelId, new ModelContent() {
            public ModelRepresentation representation() {
                return representation;
            }

            public ChunkDataSource chunks() {
                return null;
            }
        });
        var binding = new EntityModelBinding(models);
        var oldRequest = models.resourceRequest(modelId, "player", "old");
        var candidateRequest = models.resourceRequest(modelId, "player", "candidate");
        var oldLease = FakeLease.ready(modelId, target());
        var candidateLease = FakeLease.ready(modelId, target());
        binding.updateModelHash(modelId, "player", "old");
        assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
            DemandFixtures.accept(binding, oldRequest, oldLease, false, true, EntityModelBindingTest::holder));
        var failure = new com.elfmcys.ysm.expression.host.ComponentLifecycleException(getClass(),
            com.elfmcys.ysm.expression.host.ComponentLifecycleException.Phase.SET_RENDER_TARGET,
            new IllegalStateException("target hook failed"));
        binding.updateModelHash(modelId, "player", "candidate");
        assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED,
            DemandFixtures.accept(binding, candidateRequest, candidateLease, false, true, (lease, fallback) -> {
                var next = holder(lease, fallback);
                setHolderField(next, "abortSharedStateActivation", (Runnable)binding::releaseRenderTarget);
                java.util.function.BiConsumer<Runnable, java.util.function.BooleanSupplier> activation =
                    (publication, qualified) -> {
                        setHolderField(next, "sharedStateActivationStarted", true);
                        throw failure;
                    };
                setHolderField(next, "activation", activation);
                return next;
            }));
        assertNull(binding.resourceHolder());
        assertEquals(1, oldLease.closes.get());
        assertEquals(1, candidateLease.closes.get());
        assertSame(failure, binding.failure(candidateRequest));
        assertNull(binding.failure(oldRequest));
        assertEquals(1, failure.getSuppressed().length);
        var provenance = (EntityModelBinding.ActivationProvenance)failure.getSuppressed()[0];
        assertSame(oldRequest, provenance.previousRequest());
        assertSame(candidateRequest, provenance.candidateRequest());
        assertEquals(identity, provenance.previousContent());
        assertEquals(identity, provenance.candidateContent());
        assertEquals(0, provenance.getStackTrace().length);
        binding.close();
    }

    @Test
    void sharedActivationMemoryFailureDoesNotRememberContentEvenWhenCleanupFails() throws Exception {
        var models = new FakeModelAccess();
        models.contents.put(models.defaultId, content(models.defaultId));
        try (var binding = new EntityModelBinding(models)) {
            binding.updateModelHash(null, "player", "candidate");
            var request = models.defaultResourceRequest("player");
            var previous = FakeLease.ready(models.defaultId, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                DemandFixtures.accept(binding, request, previous, false, true, EntityModelBindingTest::holder));
            var memory = new OutOfMemoryError("injected shared activation failure");
            var abortFailure = new IllegalStateException("injected abort failure");
            var closeFailure = new IllegalStateException("injected candidate close failure");
            var closeCalls = new AtomicInteger();
            var candidate = FakeLease.ready(models.defaultId, target());
            candidate.onClose = () -> {
                closeCalls.incrementAndGet();
                throw closeFailure;
            };
            assertSame(memory, assertThrows(OutOfMemoryError.class,
                () -> DemandFixtures.accept(binding, request, candidate, false, true, (lease, fallback) -> {
                    var next = holder(lease, fallback);
                    setHolderField(next, "abortSharedStateActivation", (Runnable)() -> {
                        binding.releaseRenderTarget();
                        throw abortFailure;
                    });
                    java.util.function.BiConsumer<Runnable, java.util.function.BooleanSupplier> activation =
                        (publication, qualified) -> {
                            setHolderField(next, "sharedStateActivationStarted", true);
                            throw memory;
                        };
                    setHolderField(next, "activation", activation);
                    return next;
                })));
            assertNull(binding.resourceHolder());
            assertNull(binding.failure(request));
            assertEquals(1, previous.closes.get());
            assertEquals(1, closeCalls.get());
            assertArrayEquals(new Throwable[] {abortFailure, closeFailure}, memory.getSuppressed());
            var retry = FakeLease.ready(models.defaultId, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED,
                DemandFixtures.accept(binding, request, retry, false, true, EntityModelBindingTest::holder));
        }
    }

    @Test
    void fatalCleanupFailureCannotBeDowngradedByAnInstallationMemoryFailure() throws Exception {
        for (boolean shared : new boolean[] {false, true}) {
            var models = new FakeModelAccess();
            var modelId = hash(99);
            models.contents.put(modelId, content(modelId));
            try (var binding = new EntityModelBinding(models)) {
                binding.updateModelHash(modelId, "player", "candidate");
                var request = models.resourceRequest(modelId, "player", "candidate");
                var previous = FakeLease.ready(modelId, target());
                DemandFixtures.accept(binding, request, previous, false, true, EntityModelBindingTest::holder);
                var memory = new OutOfMemoryError("injected installation failure");
                var fatal = new InternalError("injected fatal cleanup failure");
                var closeCalls = new AtomicInteger();
                var candidate = FakeLease.ready(modelId, target());
                candidate.onClose = () -> {
                    closeCalls.incrementAndGet();
                    if (!shared)
                        throw fatal;
                };
                assertSame(fatal, assertThrows(InternalError.class,
                    () -> DemandFixtures.accept(binding, request, candidate, false, true, (lease, fallback) -> {
                        if (!shared)
                            throw memory;
                        var next = holder(lease, fallback);
                        setHolderField(next, "abortSharedStateActivation", (Runnable)() -> {
                            binding.releaseRenderTarget();
                            throw fatal;
                        });
                        java.util.function.BiConsumer<Runnable, java.util.function.BooleanSupplier> activation =
                            (publication, qualified) -> {
                                setHolderField(next, "sharedStateActivationStarted", true);
                                throw memory;
                            };
                        setHolderField(next, "activation", activation);
                        return next;
                    })));
                assertArrayEquals(new Throwable[] {memory}, fatal.getSuppressed());
                assertEquals(1, closeCalls.get());
                assertEquals(shared ? 1 : 0, previous.closes.get());
                assertNull(binding.failure(request));
            }
        }
    }

    @Test
    void diagnosticAllocationFailureCannotSkipSharedAbortOrCandidateClose() throws Exception {
        var models = new FakeModelAccess();
        var modelId = hash(98);
        models.contents.put(modelId, content(modelId));
        try (var binding = new EntityModelBinding(models)) {
            binding.updateModelHash(modelId, "player", "candidate");
            var request = models.resourceRequest(modelId, "player", "candidate");
            var previous = FakeLease.ready(modelId, target());
            DemandFixtures.accept(binding, request, previous, false, true, EntityModelBindingTest::holder);
            var diagnostic = new OutOfMemoryError("injected failure-memory allocation");
            var failure = new IllegalStateException("injected shared activation failure");
            var failures = EntityModelBinding.class.getDeclaredField("rejectedInstallations");
            failures.setAccessible(true);
            failures.set(binding, new HashMap<ResourceRequest, Object>() {
                private boolean first = true;

                @Override
                public Object put(ResourceRequest key, Object value) {
                    if (first) {
                        first = false;
                        throw diagnostic;
                    }
                    return super.put(key, value);
                }
            });
            var candidate = FakeLease.ready(modelId, target());
            assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED,
                DemandFixtures.accept(binding, request, candidate, false, true, (lease, fallback) -> {
                    var next = holder(lease, fallback);
                    setHolderField(next, "abortSharedStateActivation", (Runnable)binding::releaseRenderTarget);
                    java.util.function.BiConsumer<Runnable, java.util.function.BooleanSupplier> activation =
                        (publication, qualified) -> {
                            setHolderField(next, "sharedStateActivationStarted", true);
                            throw failure;
                        };
                    setHolderField(next, "activation", activation);
                    return next;
                }));
            assertNull(binding.resourceHolder());
            assertEquals(1, previous.closes.get());
            assertEquals(1, candidate.closes.get());
            assertSame(failure, binding.failure(request));
            assertTrue(List.of(failure.getSuppressed()).contains(diagnostic));
        }
    }

    private static void setHolderField(AnimatableEntity.ResourceHolder holder, String name, Object value) {
        try {
            var field = AnimatableEntity.ResourceHolder.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(holder, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void everyPrimaryRequestUsesTheFrozenHostPlan() throws Exception {
        var modelId = hash(90);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        models.leases.add(FakeLease.ready(modelId, target()));
        var binding = new EntityModelBinding(models, () -> 0L);

        binding.updateModelHash(modelId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);

        assertSame(models.host.expressionBinding(), models.requests.get(0).expressionBinding());
    }

    @Test
    void rejectedCandidateIsNotRebuiltOnSwitchBackUntilItsContentChanges() throws Exception {
        var models = new FakeModelAccess();
        var firstId = hash(94);
        var rejectedId = hash(95);
        models.contents.put(firstId, content(firstId));
        models.contents.put(rejectedId, content(rejectedId));
        models.leases.add(FakeLease.ready(firstId, target()));
        models.leases.add(FakeLease.ready(rejectedId, target()));
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        var attempts = new AtomicInteger();
        var failure = new IllegalArgumentException("invalid candidate");
        binding.updateModelHash(rejectedId);
        DemandFixtures.drive(binding, "player", "", null, (lease, fallback) -> {
            attempts.incrementAndGet();
            throw failure;
        });
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        binding.updateModelHash(rejectedId);
        DemandFixtures.drive(binding, "player", "", null, (lease, fallback) -> {
            attempts.incrementAndGet();
            throw new AssertionError("Known content must not be rebuilt");
        });
        assertEquals(1, attempts.get());
        assertEquals(2, models.acquisitions.get());
        assertSame(failure, binding.failure());
        models.contents.put(rejectedId, content(rejectedId));
        var recovered = FakeLease.ready(rejectedId, target());
        models.leases.add(recovered);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        assertSame(((AcquireResult.Ready)recovered.pollResult()).target(),
            ((AcquireResult.Ready)binding.resourceHolder().lease().poll()).target());
        DemandFixtures.close(binding);
    }

    @Test
    void defaultCandidateFailurePropagatesWithoutOrdinaryModelRecovery() throws Exception {
        var models = new FakeModelAccess();
        models.contents.put(models.defaultId, content(models.defaultId));
        var candidate = FakeLease.ready(models.defaultId, target());
        models.leases.add(candidate);
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(null);
        var failure = new IllegalStateException("invalid intrinsic default");
        assertSame(failure, assertThrows(IllegalStateException.class,
            () -> DemandFixtures.drive(binding, "player", "", "player", (lease, fallback) -> {
                throw failure;
            })));
        assertEquals(1, candidate.closes.get());
        assertEquals(1, models.acquisitions.get());
        assertSame(failure, binding.failure(models.defaultResourceRequest("player")));
        binding.updateModelHash(hash(101));
        DemandFixtures.drive(binding, "player", "", "player", (lease, fallback) -> {
            throw new AssertionError("Rejected default must not be rebuilt as a fallback");
        });
        binding.updateModelHash(null);
        DemandFixtures.drive(binding, "player", "", "player", (lease, fallback) -> {
            throw new AssertionError("Rejected default must not be rebuilt after switching back");
        });
        assertEquals(1, models.acquisitions.get());
        assertEquals(0, models.failures.get());
        models.contents.put(models.defaultId, content(models.defaultId));
        models.leases.add(FakeLease.ready(models.defaultId, target()));
        DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
        assertNotNull(binding.resourceHolder());
        assertEquals(2, models.acquisitions.get());
        DemandFixtures.close(binding);
    }

    @Test
    void replacementReleasesReadyLeasesAndCancelsReplacedPending() throws Exception {
        var firstId = hash(1);
        var secondId = hash(2);
        var thirdId = hash(3);
        var models = new FakeModelAccess();
        models.contents.put(firstId, content(firstId));
        models.contents.put(secondId, content(secondId));
        models.contents.put(thirdId, content(thirdId));
        var first = FakeLease.ready(firstId, target());
        var second = FakeLease.pending(secondId);
        var third = FakeLease.pending(thirdId);
        models.leases.add(first);
        models.leases.add(second);
        models.leases.add(third);
        var binding = new EntityModelBinding(models);

        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        var firstHolder = binding.resourceHolder();
        assertSame(((AcquireResult.Ready)first.result).target(),
            ((AcquireResult.Ready)firstHolder.lease().poll()).target());

        binding.updateModelHash(secondId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        assertSame(firstHolder, binding.resourceHolder());
        assertEquals(0, first.closes.get());

        binding.updateModelHash(thirdId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        assertEquals(1, second.closes.get());
        assertSame(firstHolder, binding.resourceHolder());

        third.result = new AcquireResult.Ready(target());
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        assertSame(((AcquireResult.Ready)third.pollResult()).target(),
            ((AcquireResult.Ready)binding.resourceHolder().lease().poll()).target());
        assertEquals(1, first.closes.get());
        assertEquals(0, third.closes.get());

        DemandFixtures.close(binding);
        assertEquals(1, third.closes.get());
    }

    @Test
    void deterministicFailureMarkerPreventsPerTickReacquisition() {
        var modelId = hash(4);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var failed = FakeLease.failed(modelId, ResourceFailure.Kind.DETERMINISTIC);
        models.leases.add(failed);
        var binding = new EntityModelBinding(models);

        binding.updateModelHash(modelId);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);
        DemandFixtures.drive(binding, "player", "default", null, EntityModelBindingTest::holder);

        assertEquals(1, models.acquisitions.get());
        assertEquals(1, models.failures.get());
        assertEquals(1, failed.closes.get());
        assertEquals(0, failed.pendingCancellations.get());
    }

    @Test
    void unavailableNonPlayerReplacementAcquiresNoYsmTarget() {
        var modelId = hash(9);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var binding = new EntityModelBinding(models);

        binding.updateModelHash(modelId);
        DemandFixtures.drive(binding, null, "", null, EntityModelBindingTest::holder);

        assertNull(binding.resourceHolder());
        assertEquals(0, models.acquisitions.get());
        assertEquals(0, models.failures.get());
    }

    @Test
    void rejectedReadyAndTemporaryFallbackHandlesAreClosed() throws Exception {
        var modelId = hash(5);
        var defaultId = hash(6);
        var models = new FakeModelAccess();
        models.defaultId = defaultId;
        models.contents.put(modelId, content(modelId));
        var rejected = FakeLease.ready(modelId, target());
        var fallbackPending = FakeLease.pending(defaultId);
        models.leases.add(rejected);
        models.leases.add(fallbackPending);
        var binding = new EntityModelBinding(models);

        binding.updateModelHash(modelId);
        DemandFixtures.drive(binding, "player", "default", null, (lease, fallback) -> null);
        DemandFixtures.drive(binding, "player", "default", null, (lease, fallback) -> null);
        assertEquals(1, models.acquisitions.get());
        assertEquals(1, rejected.closes.get());

        binding.updateModelHash(null);
        DemandFixtures.drive(binding, null, "", "player", EntityModelBindingTest::holder);
        DemandFixtures.close(binding);
        assertEquals(1, fallbackPending.closes.get());
    }

    @Test
    void severeFailureDegradesOneOwnerAndSurvivesSwitchBackUntilContentChanges() throws Exception {
        var firstId = hash(91);
        var secondId = hash(92);
        var models = new FakeModelAccess();
        var failedContent = content(firstId);
        models.contents.put(firstId, failedContent);
        models.contents.put(secondId, content(secondId));
        var first = FakeLease.ready(firstId, target());
        models.leases.add(first);
        models.leases.add(FakeLease.ready(secondId, target()));
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        binding.failExpression(severeFailure(), null, binding::releaseRenderTarget);
        assertNull(binding.resourceHolder());
        assertEquals(1, first.closes.get());
        assertEquals(1, models.failures.get());

        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        binding.updateModelHash(secondId);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        binding.updateModelHash(firstId);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        assertEquals(2, models.acquisitions.get());

        var another = new FakeModelAccess();
        another.contents.put(firstId, failedContent);
        another.leases.add(FakeLease.ready(firstId, target()));
        var otherOwner = new EntityModelBinding(another);
        otherOwner.updateModelHash(firstId);
        DemandFixtures.drive(otherOwner, "player", "", null, EntityModelBindingTest::holder);
        assertEquals(1, another.acquisitions.get());

        models.contents.put(firstId, content(firstId));
        var retried = FakeLease.ready(firstId, target());
        models.leases.add(retried);
        DemandFixtures.drive(binding, "player", "", null, EntityModelBindingTest::holder);
        assertSame(((AcquireResult.Ready)retried.pollResult()).target(),
            ((AcquireResult.Ready)binding.resourceHolder().lease().poll()).target());
        assertEquals(3, models.acquisitions.get());
        DemandFixtures.close(binding);
        DemandFixtures.close(otherOwner);
    }

    @Test
    void humanoidSevereFailureInstallsDefaultWithoutChangingAuthoritativeSelection() throws Exception {
        var modelId = hash(93);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var primary = FakeLease.ready(modelId, target());
        var fallback = FakeLease.ready(models.defaultId, target());
        models.leases.add(primary);
        models.leases.add(fallback);
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(modelId);
        DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
        binding.failExpression(severeFailure(), "player", binding::releaseRenderTarget);
        DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
        assertSame(modelId, binding.modelHash());
        assertEquals(AnimatableEntity.InstallationRelation.DEFAULT_SUBSTITUTE, binding.relation("player", ""));
        assertSame(((AcquireResult.Ready)fallback.pollResult()).target(),
            ((AcquireResult.Ready)binding.resourceHolder().lease().poll()).target());
        assertEquals(1, primary.closes.get());
        DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
        assertEquals(2, models.acquisitions.get());
        var failure = severeFailure();
        assertSame(failure, assertThrows(ExecutionFailure.class,
            () -> binding.failExpression(failure, "player", binding::releaseRenderTarget)));
        assertEquals(1, fallback.closes.get());
        DemandFixtures.close(binding);
        assertEquals(1, fallback.closes.get());
    }

    @Test
    void finalProjectionErrorSurvivesOrdinaryExpressionFailureHandling() throws Exception {
        var modelId = hash(93);
        var models = new FakeModelAccess();
        models.contents.put(modelId, content(modelId));
        var targetLease = FakeLease.ready(modelId, target());
        models.leases.add(targetLease);
        try (var binding = new EntityModelBinding(models); var module = TestExpressionModules.create(Set.of("value"));
            var runtime = new EntityExpressionRuntime()) {
            binding.updateModelHash(modelId);
            DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
            TestExpressionModules.replace(runtime, module, Map.of(), RoamingRole.PRODUCER);
            var lifecycle = new EntityExecutionLifecycle(runtime, () -> {
                runtime.clear();
                binding.releaseRenderTarget();
            }, failure -> {
                throw new AssertionError(failure);
            });
            var fatal = new InternalError("final projection");
            var inputs = new EntityExpressionRuntime.InvocationInputs(
                new InvocationInputs<net.minecraft.world.entity.Entity>() {});
            runtime.normalUpdate(inputs, evaluation -> {
                runtime.roamingState().orElseThrow().write((short)0, 7F);
                return null;
            }, delta -> {
                throw fatal;
            });

            var original = severeFailure();
            assertSame(fatal, assertThrows(InternalError.class,
                () -> binding.failExpression(original, "player", lifecycle::endInstallationUse)));
            assertEquals(List.of(original), List.of(fatal.getSuppressed()));
            assertEquals(0, runtime.generation());
            assertNull(binding.resourceHolder());
            assertEquals(1, targetLease.closes.get());
        }
    }

    @Test
    void explicitDefaultAndOrdinaryFailuresNeverEnterARecoveryLoop() throws Exception {
        var models = new FakeModelAccess();
        models.contents.put(models.defaultId, content(models.defaultId));
        var primary = FakeLease.ready(models.defaultId, target());
        models.leases.add(primary);
        var binding = new EntityModelBinding(models);
        binding.updateModelHash(null);
        DemandFixtures.drive(binding, "player", "", "player", EntityModelBindingTest::holder);
        var failure = severeFailure();
        assertSame(failure, assertThrows(ExecutionFailure.class,
            () -> binding.failExpression(failure, "player", binding::releaseRenderTarget)));
        var ordinary = new ExecutionFailure(ExecutionFailure.Reason.USER_FUNCTION_DEPTH, failure.provenance(),
            "ordinary depth failure");
        assertSame(ordinary, assertThrows(ExecutionFailure.class,
            () -> binding.failExpression(ordinary, "player", binding::releaseRenderTarget)));
        assertEquals(1, models.acquisitions.get());
        assertEquals(1, primary.closes.get());
        DemandFixtures.close(binding);
        assertEquals(1, primary.closes.get());
    }

    private static ExecutionFailure severeFailure() {
        return new ExecutionFailure(ExecutionFailure.Reason.INSTANCE_EXECUTION,
            new InvocationProvenance("player", "provider", 0, 1, 1), "instance execution failure");
    }

    private static AnimatableEntity.ResourceHolder holder(ResourceLease lease, boolean fallback) {
        return new AnimatableEntity.ResourceHolder(lease);
    }

    private static ModelRenderTarget target() throws InstantiationException {
        return (ModelRenderTarget)UnsafeUtil.getUnsafe().allocateInstance(ModelRenderTarget.class);
    }

    private static ModelId hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return ModelId.fromHash(new Hash256(bytes));
    }

    private static ModelContent content(ModelId modelId) {
        return new ModelContent() {
            @Override
            public ModelId modelId() {
                return modelId;
            }

            @Override
            public ModelRepresentation representation() {
                return null;
            }

            @Override
            public ModelFileView modelFile() {
                return null;
            }

            @Override
            public ChunkDataSource chunks() {
                return null;
            }
        };
    }

    @Test
    void initialIntrinsicSelectionDoesNotBecomeAnOrdinaryPublishedDefault() {
        var models = new FakeModelAccess();
        try (var binding = new EntityModelBinding(models)) {
            binding.requestBuiltinDefault();
            assertNull(binding.modelHash());
            var initial = binding.assignment("player", "", "player", ModelResourceDemand.Mode.ONLINE,
                ModelResourcePurpose.FULL, null);
            assertTrue(initial.request().modelId().isIntrinsicDefault());
            models.contents.put(models.defaultId, content(models.defaultId));
            assertNull(binding.modelHash());
            binding.select(models.defaultId, "player", "main", new Object());
            assertEquals(models.defaultId, binding.modelHash());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryDefaultFailureCannotRejectTheSameContentIntrinsicInstallation(boolean trackEntity) throws Exception {
        var models = new FakeModelAccess();
        models.contents.put(models.defaultId, content(models.defaultId));
        var binding = new EntityModelBinding(models);
        try (var diagnostics = new com.elfmcys.ysm.diagnostics.TraceTestScope()) {
            var scope = diagnostics.client();
            var displayedErrors = new ArrayList<String>();
            scope.setDisplay((time, level, category, content) -> {
                if (level == Level.ERROR)
                    displayedErrors.add("[" + category + "] " + content);
            });
            var world = scope.context();
            var preview = world.withGui();
            scope.set(com.elfmcys.ysm.diagnostics.TraceCategory.ENTITY, trackEntity);
            binding.updateModelHash(models.defaultId);
            var ordinary = models.resourceRequest(models.defaultId, "player", "");
            var failure = new IllegalStateException("ordinary candidate failed");
            assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED, binding.accept(ordinary,
                FakeLease.ready(models.defaultId, target()), false, false, (lease, fallback) -> {
                    throw failure;
                }, preview, 74, false));
            assertEquals(ClientDemandCoordinator.InstallationResult.REJECTED, binding.accept(ordinary,
                FakeLease.ready(models.defaultId, target()), false, false, (lease, fallback) -> {
                    throw new AssertionError("A remembered failure must bypass candidate creation");
                }, preview, 74, false));
            var intrinsic = models.defaultResourceRequest("player");
            assertNull(binding.failure(intrinsic));
            var fallbackLease = FakeLease.ready(models.defaultId, target());
            fallbackLease.role = PublishedModelId.Role.INTRINSIC_DEFAULT;
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED, binding.accept(intrinsic, fallbackLease,
                true, false, EntityModelBindingTest::holder, world, 74, false));
            assertTrue(binding.isIntrinsicDefault());
            assertEquals(models.defaultId, binding.modelHash());
            assertEquals(AnimatableEntity.InstallationRelation.DEFAULT_SUBSTITUTE, binding.relation("player", ""));
            assertSame(failure, binding.failure(ordinary));
            binding.updateModelHash(null);
            assertEquals(AnimatableEntity.InstallationRelation.DEFAULT_SUBSTITUTE, binding.relation("player", ""));
            var explicit = FakeLease.ready(models.defaultId, target());
            explicit.role = PublishedModelId.Role.INTRINSIC_DEFAULT;
            binding.accept(intrinsic, explicit, false, false, EntityModelBindingTest::holder, preview, 74, false);
            assertEquals(AnimatableEntity.InstallationRelation.MATCHING, binding.relation("player", ""));
            binding.updateModelHash(models.defaultId);
            assertEquals(AnimatableEntity.InstallationRelation.DEFAULT_SUBSTITUTE, binding.relation("player", ""));

            var reports = diagnostics.events().stream()
                .filter(event -> event.getMessage().getFormattedMessage().contains("Installation entity=74")).toList();
            var errors = reports.stream().filter(event -> event.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size());
            var report = errors.get(0).getMessage().getFormattedMessage();
            assertTrue(report.contains(failure.getMessage()));
            assertEquals(List.of(report), displayedErrors);
            var installed = reports.stream().filter(event -> event.getLevel() == Level.INFO)
                .filter(
                    event -> event.getMessage().getFormattedMessage().contains("fallback=desired_installation_failed"))
                .count();
            assertEquals(trackEntity ? 1 : 0, installed);
        } finally {
            DemandFixtures.close(binding);
        }
    }

    private static final class FakeModelAccess implements DemandFixtures.ModelAccess {
        private ClientModelSession worldSession;

        @Override
        public ClientModelSession worldModelSession() {
            return worldSession;
        }

        @Override
        public ClientModelSession.RuntimePermission worldRuntimePermission(ModelId modelId, boolean serverAssigned) {
            return worldSession == null ? ClientModelSession.RuntimePermission.ALLOWED
                : worldSession.worldRuntimePermission(modelId, serverAssigned);
        }

        @Override
        public boolean permitsAcquisition(ResourceRequest request) {
            return true;
        }

        private ClientDemandCoordinator coordinator;
        private final Map<ResourceRequest, FakeLease> active = new HashMap<>();

        @Override
        public ClientDemandCoordinator coordinator(java.util.function.LongSupplier clock) {
            if (coordinator == null)
                coordinator = new ClientDemandCoordinator(clock, this, () -> false);
            return coordinator;
        }

        private ResourceLease track(ResourceRequest request, ResourceLease lease) {
            active.put(request, (FakeLease)lease);
            return lease;
        }

        private ExpressionHost host = HOST;

        @Override
        public Object requestOwner() {
            return host;
        }

        private final HashMap<ModelId, ModelContent> contents = new HashMap<>();
        private final ArrayDeque<ResourceLease> leases = new ArrayDeque<>();
        private final ArrayDeque<ResourceLease> ready = new ArrayDeque<>();
        private final ArrayList<ResourceRequest> requests = new ArrayList<>();
        private final ArrayList<WorkPriority> priorities = new ArrayList<>();
        private final AtomicInteger acquisitions = new AtomicInteger();
        private final AtomicInteger failures = new AtomicInteger();
        private final ArrayList<ResourceRequest> uses = new ArrayList<>();
        private ModelId defaultId = hash(100);

        @Override
        public ModelId builtinDefaultModelId() {
            return defaultId;
        }

        @Override
        public ModelContent content(ModelId modelId) {
            return contents.get(modelId);
        }

        @Override
        public ModelContent content(PublishedModelId modelId) {
            return content(modelId instanceof PublishedModelId.Model model ? model.hash() : defaultId);
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
            var request = new ResourceRequest(modelId, targetId, textureName, PROFILE, host.expressionBinding());
            requests.add(request);
            return request;
        }

        @Override
        public ResourceRequest defaultResourceRequest(String targetId) {
            var request = new ResourceRequest(PublishedModelId.INTRINSIC_DEFAULT, targetId, "", PROFILE,
                host.expressionBinding(), ModelResourcePurpose.FULL);
            requests.add(request);
            return request;
        }

        @Override
        public Optional<ResourceLease> findReady(ResourceRequest request) {
            var current = active.get(request);
            if (current != null && !current.closed && current.result instanceof AcquireResult.Ready) {
                return Optional.of(new FakeLease(current.modelId, current.textureName, current.result));
            }
            var cached = ready.poll();
            if (cached != null)
                active.put(request, (FakeLease)cached);
            return Optional.ofNullable(cached);
        }

        @Override
        public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
            acquisitions.incrementAndGet();
            return track(request, leases.removeFirst());
        }

        @Override
        public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
            return getOrStart(request, priority);
        }

        @Override
        public void reportActiveModelUse(ResourceRequest request) {
            uses.add(request);
        }

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {
            failures.incrementAndGet();
        }
    }

    private static final class FakeLease implements ResourceLease {
        private Runnable onClose = () -> {
        };
        private final ModelId modelId;
        private final String textureName;
        private final AtomicInteger closes = new AtomicInteger();
        private final AtomicInteger pendingCancellations = new AtomicInteger();
        private AcquireResult result;
        private ModelResourcePurpose purpose = ModelResourcePurpose.FULL;
        private PublishedModelId.Role role;
        private boolean closed;
        private int currentQueries;
        private java.util.function.Predicate<ResourceRequest> current = request -> true;

        private FakeLease(ModelId modelId, AcquireResult result) {
            this(modelId, null, result);
        }

        private FakeLease(ModelId modelId, String textureName, AcquireResult result) {
            this.modelId = modelId;
            this.textureName = textureName;
            this.result = result;
        }

        private static FakeLease pending(ModelId modelId) {
            return new FakeLease(modelId, new AcquireResult.Pending());
        }

        private static FakeLease ready(ModelId modelId, ModelRenderTarget target) {
            return new FakeLease(modelId, new AcquireResult.Ready(target));
        }

        private static FakeLease ready(ModelId modelId, String textureName, ModelRenderTarget target) {
            return new FakeLease(modelId, textureName, new AcquireResult.Ready(target));
        }

        private static FakeLease failed(ModelId modelId, ResourceFailure.Kind kind) {
            return new FakeLease(modelId,
                new AcquireResult.Failed(new ResourceFailure(kind, new IllegalStateException("failed"))));
        }

        @Override
        public ModelResourcePurpose purpose() {
            return purpose;
        }

        @Override
        public AcquireResult poll() {
            requireOpen();
            return result;
        }

        @Override
        public boolean isCurrent(ResourceRequest request) {
            requireOpen();
            currentQueries++;
            return current.test(request) && (role == null || role == request.modelId().role())
                && (request.modelId().isIntrinsicDefault()
                    || modelId.equals(((PublishedModelId.Model)request.modelId()).hash()))
                && purpose == request.purpose()
                && (textureName == null || textureName.equals(request.requestedTexture()));
        }

        @Override
        public void close() {
            if (!closed) {
                onClose.run();
                closed = true;
                closes.incrementAndGet();
            }
        }

        @Override
        public void cancelPending() {
            if (!closed && result instanceof AcquireResult.Pending) {
                closed = true;
                pendingCancellations.incrementAndGet();
            }
        }

        private AcquireResult pollResult() {
            return result;
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("closed");
            }
        }
    }
}
