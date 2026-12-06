package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.selection.SelectionTarget;
import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.named;

import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.fromMap;

import com.elfmcys.ysm.client.entity.EntityModelDemand;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModule;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.*;
import com.elfmcys.ysm.model.resource.client.*;
import com.elfmcys.ysm.util.UnsafeUtil;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.storage.DatabaseWork;
import com.elfmcys.ysm.model.storage.PlayerPreferences;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.mojang.blaze3d.systems.RenderSystem;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import java.util.stream.Stream;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the actual cache and independent leases with a zero unused target allowance. */
class ClientDemandCoordinatorTest {
    private static final BakeProfile PROFILE = new BakeProfile("coordinator");
    private static final SelectionTarget A = target(1), B = target(2), C = target(3);

    @BeforeAll
    static void renderOwner() {
        if (!RenderSystem.isOnRenderThread())
            RenderSystem.initRenderThread();
    }

    static Stream<Arguments> pageAdmissionCases() {
        return Stream.of(-1L, 0L, 300L, 301L, 699L, 700L, 701L)
            .flatMap(previous -> Stream.of(0L, 299L, 300L, 699L, 700L).map(current -> Arguments.of(previous, current)));
    }

    @ParameterizedTest
    @MethodSource("pageAdmissionCases")
    void pagePublishesTheCompleteIndependentAdmissionMatrix(long previous, long current) throws Exception {
        try (var f = new Fixture()) {
            var first = f.coordinator.openPage("first");
            var start = Math.max(0, previous);
            f.clock.set(start);
            var page = previous < 0 ? first : f.coordinator.replacePage(first, "current");
            var modes = new ArrayList<ModelResourceDemand.Mode>();
            page.action(new ClientDemandCoordinator.PageAction() {
                public void advance(ModelResourceDemand.Mode allowed) {
                    modes.add(allowed);
                }

                public void close() {}
            });
            f.clock.set(start + current);
            page.advance();
            var expected = previous < 0 || previous > 700 || current >= 700 ? ModelResourceDemand.Mode.ONLINE
                : current >= 300 ? ModelResourceDemand.Mode.OFFLINE : ModelResourceDemand.Mode.READY;
            assertEquals(expected, page.resourceMode());
            assertEquals(List.of(expected), modes);
            assertEquals(0, f.offlineCalls);
            assertEquals(0, f.onlineCalls, "a page time gate alone never authorizes network work");
        }
    }

    @Test
    void publishedEagerPolicyChangesAtTheNextAdvanceWithoutResettingPageContinuity() throws Exception {
        try (var f = new Fixture()) {
            var previous = f.coordinator.openPage("first");
            f.clock.set(100);
            var page = f.coordinator.replacePage(previous, List.of("pack", 1, "filter"));
            var modes = new ArrayList<ModelResourceDemand.Mode>();
            page.action(new ClientDemandCoordinator.PageAction() {
                public void advance(ModelResourceDemand.Mode allowed) {
                    modes.add(allowed);
                }

                public void close() {}
            });
            assertFalse(page.eagerLoading());
            f.eager = true;
            assertFalse(page.eagerLoading());
            f.clock.set(399);
            page.advance();
            assertTrue(page.eagerLoading());
            assertEquals(ModelResourceDemand.Mode.READY, modes.get(modes.size() - 1));
            f.eager = false;
            assertTrue(page.eagerLoading());
            assertSame(page, f.coordinator.replacePage(page, List.of("pack", 1, "filter")));
            f.clock.set(400);
            page.advance();
            assertFalse(page.eagerLoading());
            assertEquals(ModelResourceDemand.Mode.OFFLINE, modes.get(modes.size() - 1));
            f.clock.set(800);
            page.advance();
            assertEquals(ModelResourceDemand.Mode.ONLINE, modes.get(modes.size() - 1));
        }
    }

    @Test
    void frameInstallationAcquiresIndependentlyAndNeverInstallsFromTick() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.local = true;
            var scope = f.coordinator.register(receiver);
            scope.useFrameInstallation();
            receiver.mode = ModelResourceDemand.Mode.OFFLINE;
            f.tick();
            f.ready(A);
            f.tick();
            assertNull(receiver.lease);
            assertTrue(scope.hasReadyInstallation());
            assertEquals(1, f.interests(A));
            var eventStart = f.events.size();
            var claim = Objects.requireNonNull(scope.claimReadyInstallation());
            assertEquals(List.of("0:acquire:1"), f.events.subList(eventStart, f.events.size()));
            assertEquals(2, f.interests(A));
            var lease = claim.takeLease();
            assertThrows(IllegalStateException.class, claim::takeLease);
            var outcome = receiver.install(claim.request(), lease, claim.fallback(), false);
            assertEquals(ClientDemandCoordinator.InstallationResult.INSTALLED, outcome);
            assertFalse(scope.hasReadyInstallation(), "the actual installation ends matching candidate demand");
            claim.close();
            assertSame(lease, receiver.lease);
            scope.close();
            assertEquals(1, f.interests(A), "the binding owns the transferred lease after scope retirement");
            receiver.close();
            assertEquals(0, f.interests(A));
        }
    }

    @Test
    void readyPublishedBetweenTicksCanEnterTheNextFrameWithoutWaitingForDemandTick() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.local = true;
            receiver.mode = ModelResourceDemand.Mode.OFFLINE;
            var scope = f.coordinator.register(receiver);
            scope.useFrameInstallation();
            f.tick();
            assertFalse(scope.hasReadyInstallation());
            f.complete(A);
            f.cache.tick();
            var before = f.events.size();
            assertTrue(scope.hasReadyInstallation());
            assertEquals(List.of("0:acquire:1", "0:release:1"), f.events.subList(before, f.events.size()));
            assertNull(receiver.lease, "Ready discovery cannot install before frame admission");
            assertEquals(1, f.offlineCalls);
            assertEquals(0, f.onlineCalls);
            assertEquals(1, f.starts.size());
            try (var claim = Objects.requireNonNull(scope.claimReadyInstallation())) {
                assertNull(receiver.lease);
                assertEquals(2, f.interests(A));
            }
            assertEquals(1, f.interests(A));
        }
    }

    @Test
    void firstRenderCanDiscoverReadyDuringThePageWaitAndKeepsItsAnchorAcrossTheFirstTick() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var request = f.resourceRequest(A.modelId(), "player", "main", ModelResourcePurpose.GUI, null);
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.complete(A);
                f.cache.tick();
                var previous = f.coordinator.openPage("previous");
                f.clock.set(100);
                var page = f.coordinator.replacePage(previous, "new");
                receiver.mode = ModelResourceDemand.Mode.READY;
                var scope = f.coordinator.register(receiver);
                scope.useFrameInstallation();
                page.entity(scope);
                page.advance();
                assertTrue(scope.hasReadyInstallation());
                assertNull(receiver.lease, "a Ready hit still requires the frame's new-card admission");
                assertEquals(2, f.interests(A));
                var before = List.copyOf(f.events);
                f.tick();
                assertEquals(before, f.events, "the first tick must preserve the first-render anchor");
                assertEquals(0, f.offlineCalls);
                assertEquals(0, f.onlineCalls);
                try (var claim = Objects.requireNonNull(scope.claimReadyInstallation())) {
                    assertNull(receiver.lease);
                }
                assertEquals(2, f.interests(A));
                page.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"OFFLINE"})
    void readyOnlyMissDoesNotCancelRestartOrDowngradeAnExistingAcquisition(ModelResourceDemand.Mode mode)
        throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var probe = new Probe();
            f.offlineProbe = probe;
            receiver.mode = mode;
            var scope = f.coordinator.register(receiver);
            scope.useFrameInstallation();
            f.tick();
            for (int frame = 0; frame < 3; frame++) {
                assertFalse(scope.hasReadyInstallation());
                assertNull(scope.claimReadyInstallation());
                assertFalse(probe.closed);
            }
            f.tick();
            assertFalse(probe.closed);
            assertEquals(mode == ModelResourceDemand.Mode.OFFLINE ? 1 : 0, f.offlineCalls);
            assertEquals(0, f.onlineCalls);
            assertEquals(0, f.starts.size());
            var request = receiver.assignment().request();
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.complete(A);
                f.cache.tick();
                assertTrue(scope.hasReadyInstallation());
                assertTrue(probe.closed, "only an acquired Ready replacement can retire the old probe");
                assertEquals(2, f.interests(A));
                assertNull(receiver.lease);
            }
        }
    }

    @Test
    void readyOnlyLookupRechecksNewUsePermissionBeforeTakingAResidentCapability() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var request = receiver.assignment().request();
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.complete(A);
                f.cache.tick();
                var scope = f.coordinator.register(receiver);
                scope.useFrameInstallation();
                f.denied.add(A.modelId());
                var before = List.copyOf(f.events);
                assertFalse(scope.hasReadyInstallation());
                assertNull(scope.claimReadyInstallation());
                assertEquals(before, f.events);
                f.denied.remove(A.modelId());
                assertTrue(scope.hasReadyInstallation());
                f.denied.add(A.modelId());
                assertNull(scope.claimReadyInstallation());
                assertEquals(2, f.interests(A), "the earlier anchor retains its accepted ownership");
                assertEquals(0, f.offlineCalls);
                assertEquals(0, f.onlineCalls);
            }
        }
    }

    @Test
    void unsubmittedAndBusyFrameClaimsCloseOnlyTheirOwnCapabilityAndCanRetry() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var request = f.resourceRequest(A.modelId(), "player", "main", ModelResourcePurpose.GUI, null);
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.ready(A);
                var scope = f.coordinator.register(receiver);
                scope.useFrameInstallation();
                receiver.mode = ModelResourceDemand.Mode.READY;
                f.tick();
                var rejectedSubmission = Objects.requireNonNull(scope.claimReadyInstallation());
                rejectedSubmission.close();
                assertEquals(2, f.interests(A));
                f.tick();
                var busy = Objects.requireNonNull(scope.claimReadyInstallation());
                receiver.busy = true;
                var lease = busy.takeLease();
                var outcome = receiver.install(busy.request(), lease, false, false);
                assertEquals(ClientDemandCoordinator.InstallationResult.BUSY, outcome);
                lease.close();
                busy.close();
                f.tick();
                assertTrue(scope.hasReadyInstallation());
                var finalClaim = Objects.requireNonNull(scope.claimReadyInstallation());
                var taskLease = finalClaim.takeLease();
                scope.close();
                finalClaim.close();
                taskLease.close();
                f.tick();
                assertNull(scope.claimReadyInstallation());
                assertEquals(1, f.interests(A));
                assertEquals(1, f.starts.size(), "claim/retry never starts a new load");
            }
        }
    }

    @Test
    void frameUseDefersPageRetirementAndStillClosesEverySiblingOnFailure() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var page = f.coordinator.openPage("old");
            var scope = f.coordinator.register(receiver);
            page.entity(scope);
            var calls = new ArrayList<String>();
            var primary = new IllegalStateException("first cleanup");
            var secondary = new IllegalArgumentException("second cleanup");
            page.action(new ClientDemandCoordinator.PageAction() {
                public void advance(ModelResourceDemand.Mode allowed) {}

                public void close() {
                    calls.add("first");
                    throw primary;
                }
            });
            page.action(new ClientDemandCoordinator.PageAction() {
                public void advance(ModelResourceDemand.Mode allowed) {}

                public void close() {
                    calls.add("second");
                    throw secondary;
                }
            });
            var frame = page.beginFrame();
            assertThrows(IllegalStateException.class, page::beginFrame);
            var replacement = f.coordinator.replacePage(page, "new");
            assertTrue(page.isClosed());
            assertFalse(scope.isClosed());
            assertTrue(calls.isEmpty());
            assertThrows(IllegalStateException.class, page::beginFrame);
            assertSame(primary, assertThrows(IllegalStateException.class, frame::close));
            assertEquals(List.of("first", "second"), calls);
            assertArrayEquals(new Throwable[] {secondary}, primary.getSuppressed());
            assertTrue(scope.isClosed());
            frame.close();
            assertFalse(replacement.isClosed());
        }
    }

    @Test
    void pageCloseRetainsTheInstallationUntilItsInFlightSegmentIsSampled(@TempDir Path root) throws Exception {
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        try (var f = new Fixture();
            var store = GuiPlayerAnimationCacheTest.gui(factory, GuiSegmentResidencyTest.definition(2, 40, true));
            var closing = new EntityExpressionRuntime(); var surviving = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(closing, store);
            GuiSegmentResidencyTest.install(surviving, store);
            var bone = GuiSegmentResidencyTest.bone(store);
            var survivorSegment = GuiSegmentResidencyTest.segment(surviving, bone);
            var page = f.coordinator.openPage("preview");
            page.action(new ClientDemandCoordinator.PageAction() {
                @Override
                public void advance(ModelResourceDemand.Mode allowed) {}

                @Override
                public void close() {
                    closing.clear();
                }
            });
            var entered = new CountDownLatch(1);
            var closingPage = new CountDownLatch(1);

            try (var frame = page.beginFrame()) {
                var pose = new FutureTask<>(() -> {
                    entered.countDown();
                    assertTrue(closingPage.await(5, TimeUnit.SECONDS));
                    var segment = GuiSegmentResidencyTest.segment(closing, bone);
                    assertNotSame(survivorSegment, segment);
                    return GuiSegmentResidencyTest.value(closing, segment);
                });
                var worker = new Thread(pose);
                worker.start();
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    page.close();
                    assertTrue(page.isClosed());
                    assertEquals(2, store.activeUses());
                } finally {
                    closingPage.countDown();
                    worker.join(5000);
                    assertFalse(worker.isAlive());
                }
                assertEquals(40.5f, pose.get(5, TimeUnit.SECONDS));
                assertEquals(2, store.activeUses());
            }
            assertEquals(1, store.activeUses());
            assertSame(survivorSegment, GuiSegmentResidencyTest.segment(surviving, bone));
            assertEquals(40.5f, GuiSegmentResidencyTest.value(surviving, survivorSegment));
        }
    }

    @Test
    void closingAnActivePageSealsHoverAndEntityAcquisitionBeforeDeferredCleanup() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var page = f.coordinator.openPage("list");
            var scope = f.coordinator.register(receiver);
            scope.useFrameInstallation();
            receiver.mode = ModelResourceDemand.Mode.OFFLINE;
            page.entity(scope);
            page.pointer(A);
            f.clock.set(300);
            page.advance();
            var frame = page.beginFrame();
            page.close();
            assertFalse(scope.isClosed());
            f.tick();
            assertEquals(0, f.offlineCalls);
            assertEquals(0, f.onlineCalls);
            assertNull(scope.claimReadyInstallation());
            frame.close();
            assertTrue(scope.isClosed());
        }
    }

    @Test
    void transferredFrameCandidateHasNoCompletionProtocolAndRetainsOnlyItsOwnUse() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var request = f.resourceRequest(A.modelId(), "player", "main", ModelResourcePurpose.GUI, null);
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.ready(A);
                var scope = f.coordinator.register(receiver);
                scope.useFrameInstallation();
                f.tick();
                var claim = Objects.requireNonNull(scope.claimReadyInstallation());
                var taskLease = claim.takeLease();
                claim.close();
                assertTrue(taskLease.poll() instanceof AcquireResult.Ready);
                scope.close();
                assertTrue(taskLease.poll() instanceof AcquireResult.Ready);
                taskLease.close();
                claim.close();
                assertEquals(1, f.interests(A));
            }
        }
    }

    @Test
    void localPlayerDemandKeepsAnIndependentGuiFlightAndPageCloseCannotCancelFull() throws Exception {
        try (var f = new Fixture()) {
            f.local = true;
            var page = f.coordinator.openPage("list");
            f.hover(page, A, false);
            var producer = f.pending.get(A.modelId());
            assertEquals(WorkPriority.BACKGROUND, f.priorities.get(A.modelId()));
            var player = new Receiver(f, A, ModelResourcePurpose.FULL);
            player.scope = f.coordinator.register(player, WorkPriority.LOCAL_PLAYER);
            f.at(1001);
            assertEquals(WorkPriority.LOCAL_PLAYER, f.priorities.get(A.modelId()));
            var full = f.pending.get(A.modelId());
            assertNotSame(producer, full);
            assertFalse(producer.isCancelled());
            assertEquals(2, f.starts.size());
            assertEquals(2, f.interests(A));
            page.close();
            f.cache.tick();
            assertTrue(producer.isCancelled());
            assertFalse(full.isCancelled());
            assertEquals(1, f.interests(A));
        }
    }

    @Test
    void readyPublishedByAnotherConsumerDoesNotActivateAStaticCard() throws Exception {
        try (var f = new Fixture(); var player = new Receiver(f, A, ModelResourcePurpose.FULL);
            var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.coordinator.register(player);
            f.tick();
            f.ready(A);
            var page = f.coordinator.openPage("list");
            page.card(card, A, true);
            f.at(1000);
            assertNull(card.scope);
            assertNull(card.lease);
            assertEquals(1, f.starts.size());
            page.close();
            assertInstanceOf(AcquireResult.Ready.class, player.lease.poll());
        }
    }

    @Test
    void pointerExitRetiresTheReceiverImmediatelyAndReentryNeedsThreeHundredMillis() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var page = f.coordinator.openPage("list");
            page.card(card, A, true);
            page.pointer(A);
            assertTrue(card.soundInteraction);
            f.at(299);
            assertNull(card.scope);
            f.at(300);
            f.ready(A);
            assertNotNull(card.lease);
            assertEquals(ModelResourcePurpose.GUI, card.lease.purpose());
            var original = card.scope;
            page.pointer(null);
            assertFalse(card.soundInteraction);
            assertTrue(original.isClosed());
            assertNull(card.lease);
            assertEquals(1, f.interests(A), "only the independently admitted preparation remains");
            page.pointer(A);
            f.at(599);
            assertNull(card.lease);
            f.at(600);
            assertNotSame(original, card.scope);
            assertNotNull(card.lease);
            page.close();
            assertNull(card.lease);
            assertEquals(0, f.interests(A));
        }
    }

    @Test
    void latePreparationCannotReactivateAnExitedCard() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            var page = f.coordinator.openPage("list");
            page.card(card, A, true);
            f.hover(page, A, false);
            page.pointer(null);
            f.ready(A);
            assertNull(card.lease);
            assertTrue(card.scope.isClosed());
            assertEquals(1, f.interests(A));
            page.close();
            assertEquals(0, f.interests(A));
        }
    }

    @Test
    void pointerReentryDuringAFrameStillRevokesThePreviousInteraction() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.eager = true;
            var page = f.coordinator.openPage("list");
            page.card(card, A, true);
            page.pointer(A);
            assertTrue(card.soundInteraction);

            try (var frame = page.beginFrame()) {
                page.pointer(null);
                page.pointer(A);
                assertEquals(0, card.soundRevocations);
            }

            assertEquals(1, card.soundRevocations);
            assertTrue(card.soundInteraction);
        }
    }

    @Test
    void eagerUsesOfflineGuiAndConfigurationChangesPreserveThePointerStart() throws Exception {
        try (var f = new Fixture(); var a = new Receiver(f, A, ModelResourcePurpose.GUI);
            var b = new Receiver(f, B, ModelResourcePurpose.GUI)) {
            f.eager = f.local = true;
            var page = f.coordinator.openPage("list");
            page.card(a, A, true);
            page.card(b, B, true);
            page.pointer(A);
            f.tick();
            f.ready(A);
            f.ready(B);
            assertNotNull(a.lease);
            assertNotNull(b.lease);
            assertEquals(0, f.onlineCalls);
            assertTrue(f.requests.stream().allMatch(request -> request.purpose() == ModelResourcePurpose.GUI));
            assertEquals(WorkPriority.BACKGROUND, f.priorities.get(A.modelId()));
            assertEquals(WorkPriority.BACKGROUND, f.priorities.get(B.modelId()));
            page.pointer(B);
            assertFalse(a.soundInteraction);
            assertTrue(b.soundInteraction);
            assertNotNull(a.lease, "sound stops without unloading eager previews");
            page.pointer(A);
            f.eager = false;
            f.at(299);
            assertNull(a.lease);
            assertNull(b.lease);
            assertSame(page, f.coordinator.replacePage(page, "list"));
            page.pointer(A);
            f.at(300);
            f.ready(A);
            assertNotNull(a.lease);
            assertNull(b.lease);
            f.eager = true;
            f.at(301);
            assertFalse(b.scope.isClosed());
            assertEquals(1, f.onlineCalls, "Online admission delegates the local probe to the resource owner");
        }
    }

    @Test
    void eagerCardsOnlyPrepareTheDefaultAndCanReceiveAnAlreadyReadyVariant() throws Exception {
        var variant = new SelectionTarget(A.modelId(), "accent");
        try (var f = new Fixture(); var defaultCard = new Receiver(f, A, ModelResourcePurpose.GUI);
            var variantCard = new Receiver(f, variant, ModelResourcePurpose.GUI)) {
            f.eager = f.local = true;
            var page = f.coordinator.openPage("textures");
            page.card(defaultCard, A, true);
            page.card(variantCard, variant, false);
            f.tick();
            f.ready(A);
            assertEquals(List.of(A.texture()), f.requests.stream().map(ResourceRequest::requestedTexture).toList());
            assertEquals(0, f.onlineCalls);
            assertTrue(defaultCard.hasInstallation());
            assertFalse(variantCard.hasInstallation());

            var request =
                f.resourceRequest(variant.modelId(), "player", variant.texture(), ModelResourcePurpose.GUI, null);
            try (var outside = f.getOrStartOffline(request, WorkPriority.BACKGROUND)) {
                f.ready(variant);
                assertInstanceOf(AcquireResult.Ready.class, outside.poll());
            }
            assertTrue(variantCard.hasInstallation());
            assertEquals(ModelResourcePurpose.GUI, variantCard.lease.purpose());
            assertEquals(List.of(A.texture(), variant.texture()),
                f.requests.stream().map(ResourceRequest::requestedTexture).toList());
        }
    }

    @Test
    void eagerPageWithOnlyColdVariantsStartsGuiWorkOnlyAfterTheInteractionDwell() throws Exception {
        var variant = new SelectionTarget(A.modelId(), "accent");
        try (var f = new Fixture(); var card = new Receiver(f, variant, ModelResourcePurpose.GUI)) {
            f.eager = f.local = true;
            var page = f.coordinator.openPage("textures");
            page.card(card, variant, false);
            f.at(1000);
            assertEquals(0, f.offlineCalls);
            assertEquals(0, f.onlineCalls);
            assertFalse(card.hasInstallation());

            page.pointer(variant);
            f.at(1299);
            assertTrue(f.requests.isEmpty());
            f.at(1300);
            var request = f.requests.get(0);
            assertEquals(1, f.requests.size());
            assertEquals(ModelResourcePurpose.GUI, request.purpose());
            assertEquals(variant.texture(), request.requestedTexture());
            f.ready(variant);
            assertTrue(card.hasInstallation());
        }
    }

    @Test
    void offlineMissAndHoverFailureReportDistinctPresentationFacts() throws Exception {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.eager = true;
            var page = f.coordinator.openPage("list");
            page.card(receiver, A, true);
            f.tick();
            assertFalse(page.preparing(A));
            assertNull(page.preparationFailure(A));
            f.hover(page, A, false);
            assertTrue(page.preparing(A));
            var failure = new IllegalStateException("preparation failed");
            f.pending.get(A.modelId()).completeExceptionally(failure);
            f.tick();
            assertFalse(page.preparing(A));
            assertNotNull(page.preparationFailure(A));
            page.close();
            assertNull(page.preparationFailure(A));
        }
    }

    @Test
    void offlineMissCanAdvanceOnlineAtTheInteractionBoundaryWithoutFullResources() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.eager = true;
            var page = f.coordinator.openPage("list");
            page.card(card, A, true);
            f.tick();
            assertTrue(f.offlineCalls > 0);
            assertEquals(0, f.onlineCalls);
            page.pointer(A);
            f.at(299);
            assertEquals(0, f.onlineCalls);
            f.at(300);
            assertEquals(1, f.onlineCalls);
            assertEquals(ModelResourcePurpose.GUI, f.requests.get(0).purpose());
            f.ready(A);
            assertFalse(card.full);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,DECIDED", "true,QUEUED", "true,PUBLISHED", "false,DECIDED", "false,QUEUED", "false,PUBLISHED"})
    void hoverRecoversOfflineCorruptionAtAnyStageOfFailurePublication(boolean automatic, OfflineFailureStage stage)
        throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.sharedOffline = true;
            f.eager = automatic;
            var opened = f.coordinator.openPage("first");
            var page = opened;
            if (!automatic) {
                f.at(1);
                page = f.coordinator.replacePage(opened, "fast replacement");
            }
            page.card(card, A, automatic);
            page.pointer(A);
            f.at(automatic ? 0 : 301);
            assertEquals(List.of(A.modelId()), f.starts);
            assertEquals(0, f.onlineCalls);
            var damage = AssetLoadException.content("damaged chunk");
            var oldFlight = f.pending.get(A.modelId());
            assertFalse(f.offlineWork.canRecoverCorruption(damage));
            if (stage != OfflineFailureStage.DECIDED)
                oldFlight.complete(ModelRenderTargetLoader.failure(damage));
            if (stage == OfflineFailureStage.PUBLISHED) {
                f.tick();
                assertSame(damage, page.preparationFailure(A));
            }
            f.clock.set(automatic ? 300 : 701);
            f.coordinator.tick();
            assertNull(page.preparationFailure(A));
            assertEquals(List.of(A.modelId(), A.modelId()), f.starts);
            assertEquals(1, f.onlineCalls);
            if (stage == OfflineFailureStage.DECIDED)
                oldFlight.complete(ModelRenderTargetLoader.failure(damage));
            f.ready(A);
            assertTrue(card.hasInstallation());
            assertFalse(card.full);
            assertNull(page.preparationFailure(A));
        }
    }

    private enum OfflineFailureStage {
        DECIDED, QUEUED, PUBLISHED
    }

    @Test
    void hoverRecoverySkipsASecondFlightThatAlreadyFailedOffline() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.sharedOffline = true;
            f.eager = true;
            var page = f.coordinator.openPage("first");
            page.card(card, A, true);
            page.pointer(A);
            f.at(0);
            f.at(300);
            assertEquals(List.of(A.modelId()), f.starts);
            assertEquals(1, f.onlineCalls);

            // A transfer withdrawal can settle offline after another online consumer has joined.
            var firstDamage = AssetLoadException.content("first offline probe");
            f.offlineWork.recordOfflineCorruption(firstDamage);
            f.pending.get(A.modelId()).complete(ModelRenderTargetLoader.failure(firstDamage));
            f.cache.tick();

            try (var offline = f.getOrStartOffline(f.requests.get(0), WorkPriority.BACKGROUND)) {
                var secondDamage = AssetLoadException.content("second offline probe");
                assertFalse(f.offlineWork.canRecoverCorruption(secondDamage));
                f.pending.get(A.modelId()).complete(ModelRenderTargetLoader.failure(secondDamage));
                f.coordinator.tick();
                assertEquals(List.of(A.modelId(), A.modelId(), A.modelId()), f.starts);
                assertEquals(2, f.onlineCalls);
                var secondFailure = assertInstanceOf(AcquireResult.Failed.class, offline.poll());
                assertSame(secondDamage, secondFailure.failure().cause());
                f.ready(A);
                assertTrue(card.hasInstallation());
                assertNull(page.preparationFailure(A));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void hoverAdmissionIncludesTheBoundaryAndExitRetainsTheExactPurpose(boolean ready) throws Exception {
        try (var f = new Fixture()) {
            var page = f.coordinator.openPage("list");
            page.pointer(A);
            f.tick();
            f.at(299);
            assertEquals(0, f.starts.size());
            f.at(300);
            assertEquals(List.of(A.modelId()), f.starts);
            if (ready)
                f.ready(A);
            page.pointer(null);
            f.at(800);
            assertTrue(f.interests(A) > 0);
            page.pointer(B);
            f.at(1099);
            assertEquals(1, f.starts.size());
            f.at(1100);
            assertEquals(2, f.starts.size());
            assertEquals(0, f.interests(A));
            assertTrue(f.interests(B) > 0);
        }
    }

    @Test
    void busyInstallationKeepsReadyWithoutWaitingAndRetirementClosesOnlyItsInterest() throws Exception {
        try (var f = new Fixture()) {
            var endpoint = new Receiver(f, A, ModelResourcePurpose.FULL);
            endpoint.busy = true;
            var scope = f.coordinator.register(endpoint);
            f.tick();
            f.ready(A);
            assertNull(endpoint.lease);
            assertTrue(f.interests(A) > 0);
            endpoint.busy = false;
            f.tick();
            assertNotNull(endpoint.lease);
            scope.close();
            assertInstanceOf(AcquireResult.Ready.class, endpoint.lease.poll());
            endpoint.close();
            f.cache.tick();
        }
    }

    @Test
    void pageIdentitySurvivesRebuildAndLateOldCloseCannotRetireReplacement() throws Exception {
        try (var f = new Fixture()) {
            f.local = true;
            var old = f.coordinator.openPage(List.of("A", "B"));
            f.hover(old, A, false);
            assertSame(old, f.coordinator.replacePage(old, List.of("A", "B")));
            assertTrue(f.interests(A) > 0);
            var replacement = f.coordinator.replacePage(old, List.of("B", "A"));
            assertEquals(0, f.interests(A));
            f.hover(replacement, B, false);
            old.close();
            assertTrue(f.interests(B) > 0);
            replacement.close();
            f.cache.tick();
            assertEquals(0, f.cache.loadingCount());
            assertTrue(f.pending.get(B.modelId()).isCancelled());
        }
    }

    @Test
    void pageAndHoverClocksAreIndependentAndRebuildDoesNotRenewEither() throws Exception {
        try (var f = new Fixture()) {
            var old = f.coordinator.openPage("first");
            var next = f.coordinator.replacePage(old, "second");
            var modes = new ArrayList<ModelResourceDemand.Mode>();
            next.action(new ClientDemandCoordinator.PageAction() {
                public void advance(ModelResourceDemand.Mode mode) {
                    modes.add(mode);
                }

                public void close() {}
            });
            next.pointer(A);
            f.at(299);
            assertTrue(f.starts.isEmpty());
            assertEquals(ModelResourceDemand.Mode.READY, modes.get(modes.size() - 1));
            assertSame(next, f.coordinator.replacePage(next, "second"));
            f.at(301);
            assertTrue(f.starts.isEmpty());
            assertEquals(1, f.offlineCalls);
            assertEquals(ModelResourceDemand.Mode.OFFLINE, modes.get(modes.size() - 1));
            f.at(700);
            assertEquals(1, f.onlineCalls);
            f.at(701);
            assertEquals(1, f.onlineCalls);
            assertEquals(ModelResourceDemand.Mode.ONLINE, modes.get(modes.size() - 1));
        }
    }

    @ParameterizedTest
    @CsvSource({"300,false", "301,false", "700,false", "701,true"})
    void eagerCardsDoNotStartLocalWorkUntilTheirPageIsAdmitted(long previousDuration, boolean immediate)
        throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.eager = f.local = true;
            var previous = f.coordinator.openPage("first");
            f.clock.set(previousDuration);
            var page = f.coordinator.replacePage(previous, "second");
            page.card(card, A, true);
            f.tick();
            assertEquals(immediate ? 1 : 0, f.offlineCalls);
            f.at(previousDuration + 299);
            assertEquals(immediate ? 1 : 0, f.offlineCalls);
            f.at(previousDuration + 300);
            assertEquals(1, f.offlineCalls);
            f.at(previousDuration + 301);
            f.at(previousDuration + 701);
            assertEquals(1, f.offlineCalls);
            assertEquals(List.of(A.modelId()), f.starts);
            assertEquals(0, f.onlineCalls, "automatic cards never fetch remote content");
            page.close();
            assertEquals(0, f.interests(A));
        }
    }

    @Test
    void aQualifiedCardCanReuseReadyBeforeLocalAdmission() throws Exception {
        try (var f = new Fixture(); var card = new Receiver(f, A, ModelResourcePurpose.GUI)) {
            f.eager = true;
            var request = f.resourceRequest(A.modelId(), "player", "main", ModelResourcePurpose.GUI, null);
            try (var producer = f.start(request, WorkPriority.BACKGROUND)) {
                f.ready(A);
                var previous = f.coordinator.openPage("first");
                f.clock.set(100);
                var page = f.coordinator.replacePage(previous, "second");
                page.card(card, A, true);
                f.tick();
                assertNotNull(card.lease);
                assertEquals(0, f.offlineCalls);
                assertEquals(0, f.onlineCalls);
                page.close();
                assertInstanceOf(AcquireResult.Ready.class, producer.poll());
            }
        }
    }

    @Test
    void onlineAdmissionPromotesAPendingOfflineUseAtTheNetworkGate() throws Exception {
        try (var f = new Fixture()) {
            f.offlineProbe = new Probe();
            var previous = f.coordinator.openPage("first");
            f.clock.set(100);
            var page = f.coordinator.replacePage(previous, "second");
            page.pointer(A);
            f.at(400);
            assertEquals(1, f.offlineCalls);
            f.at(401);
            f.at(801);
            assertTrue(f.offlineProbe.closed);
            assertEquals(1, f.offlineCalls);
            assertEquals(1, f.onlineCalls);
            f.clock.set(1000);
            f.offlineProbe.missing = true;
            f.tick();
            assertEquals(1, f.offlineCalls);
            assertEquals(1, f.onlineCalls, "900 ms miss does not start another dwell interval");
        }
    }

    @ParameterizedTest
    @CsvSource({"BACKGROUND", "LOCAL_PLAYER"})
    void nonWorldReceiversCanStartTheirNextAssignmentImmediately(WorkPriority priority) {
        try (var f = new Fixture(); var receiver = new Receiver(f, A, ModelResourcePurpose.FULL)) {
            f.coordinator.register(receiver, priority);
            f.tick();
            receiver.target = B;
            f.at(10);
            assertEquals(2, f.onlineCalls);
            assertEquals(0, f.offlineCalls);
        }
    }

    @Test
    void detachingTheLastCardLeavesItsAcceptedProbeAndSiblingUsesAlive() throws Exception {
        try (var f = new Fixture(); var a = new Receiver(f, A, ModelResourcePurpose.GUI);
            var b = new Receiver(f, B, ModelResourcePurpose.GUI)) {
            f.local = f.eager = true;
            var page = f.coordinator.openPage("list");
            page.card(a, A, true);
            page.card(b, B, true);
            f.tick();
            var pending = f.pending.get(A.modelId());
            page.removeCard(a);
            a.deactivate();
            f.tick();
            assertFalse(pending.isCancelled());
            assertEquals(1, f.interests(A));
            f.ready(A);
            assertEquals(0, f.interests(A));
            f.ready(B);
            assertNotNull(b.lease);
            page.close();
            assertNull(b.lease);
        }
    }

    @Test
    void anEntityKeepsItsAcceptedReceivingLeaseAfterPermissionRevocation() throws Exception {
        try (var f = new Fixture(); var host = new Receiver(f, A, ModelResourcePurpose.FULL)) {
            f.coordinator.register(host);
            f.tick();
            assertEquals(1, f.interests(A));
            f.denied.add(A.modelId());
            f.ready(A);
            assertTrue(host.hasInstallation());
            assertTrue(host.full);
            assertEquals(1, f.interests(A));
            try (var replacement = new Receiver(f, A, ModelResourcePurpose.FULL)) {
                f.coordinator.register(replacement);
                f.tick();
                assertFalse(replacement.hasInstallation());
            }
        }
    }

    private static final class Probe implements ResourceLease {
        private ResourceRequest request;
        private boolean missing;
        private boolean closed;

        public ModelResourcePurpose purpose() {
            return request.purpose();
        }

        public AcquireResult poll() {
            if (closed)
                return new AcquireResult.Ended();
            return missing ? new AcquireResult.Missing() : new AcquireResult.Pending();
        }

        public boolean isCurrent(ResourceRequest candidate) {
            return !closed && request.equals(candidate);
        }

        public void cancelPending() {
            close();
        }

        public void close() {
            closed = true;
        }
    }

    private static final class Fixture implements ClientDemandCoordinator.Resources, AutoCloseable {
        final AtomicLong clock = new AtomicLong();
        final List<String> events = new ArrayList<>();
        final Object owner = new Object();
        final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);
        final ModelRenderTargetCache cache = new ModelRenderTargetCache(scheduler, ignored -> {
        }, ignored -> {
        }, ignored -> {
            throw new AssertionError("testing candidate");
        }, () -> 8, () -> 0);
        final Map<ModelId, ModelContent> contents = new HashMap<>();
        final Map<ModelId, CompletableFuture<ModelRenderTargetLoader.LoadResult>> pending = new HashMap<>();
        final List<ModelId> starts = new ArrayList<>();
        final Set<ModelId> denied = new HashSet<>();
        final Map<ModelId, Integer> interests = new HashMap<>();
        final ClientDemandCoordinator coordinator;
        boolean eager;
        final List<ResourceRequest> requests = new ArrayList<>();
        final Map<ModelId, WorkPriority> priorities = new HashMap<>();
        int offlineCalls;
        boolean local;
        int onlineCalls;
        int contentReads;
        Probe offlineProbe;
        boolean sharedOffline;
        ModelRenderTargetCache.FlightWork offlineWork;

        Fixture() {
            coordinator = new ClientDemandCoordinator(clock::get, this, () -> this.eager);
        }

        void event(String effect) {
            events.add(clock.get() + ":" + effect);
        }

        ModelId sourceId(PublishedModelId id) {
            return id instanceof PublishedModelId.Model model ? model.hash() : hash(0);
        }

        public ModelContent content(PublishedModelId id) {
            return content(sourceId(id));
        }

        int marker(ModelId id) {
            return Integer.parseInt(id.toString().substring(5, 7), 16);
        }

        void tick() {
            cache.tick();
            coordinator.tick();
        }

        void at(long millis) {
            clock.set(millis);
            tick();
        }

        void hover(ClientDemandCoordinator.PageScope page, SelectionTarget target, boolean ready) throws Exception {
            page.pointer(target);
            clock.addAndGet(301);
            tick();
            if (ready)
                ready(target);
        }

        void ready(SelectionTarget target) throws Exception {
            complete(target);
            tick();
        }

        void complete(SelectionTarget target) throws Exception {
            complete(pending.get(target.modelId()));
        }

        void complete(CompletableFuture<ModelRenderTargetLoader.LoadResult> future) throws Exception {
            var value = metadataTarget(hash(0), List.of());
            future.complete(
                new ModelRenderTargetLoader.LoadResult.Ready(ModelRenderTargetLoader.ModelCandidate.testing(value)));
        }

        int interests(SelectionTarget target) {
            return interests.getOrDefault(target.modelId(), 0);
        }

        public ModelContent content(ModelId id) {
            contentReads++;
            return contents.computeIfAbsent(id, ClientDemandCoordinatorTest::content);
        }

        public ResourceRequest resourceRequest(ModelId id, String target, String texture, ModelResourcePurpose purpose,
            Class<?> subject) {
            return new ResourceRequest(id, target, texture, PROFILE, ExpressionBinding.standalone(), purpose);
        }

        public ResourceRequest defaultResourceRequest(String target, ModelResourcePurpose purpose, Class<?> subject) {
            return new ResourceRequest(PublishedModelId.INTRINSIC_DEFAULT, target, "", PROFILE,
                ExpressionBinding.standalone(), purpose);
        }

        public boolean permitsAcquisition(ResourceRequest request) {
            return !denied.contains(sourceId(request.modelId()));
        }

        RenderTargetKey key(ResourceRequest request, boolean full) {
            return new RenderTargetKey(request.targetId(), request.requestedTexture(), PROFILE,
                request.expressionBinding(), full ? ModelResourcePurpose.FULL : request.purpose(),
                request.modelId().role());
        }

        public Optional<ResourceLease> findReady(ResourceRequest request) {
            if (!permitsAcquisition(request))
                return Optional.empty();

            return cache.findReady(request, content(sourceId(request.modelId())), key(request, false),
                (identity, key, asked) -> true).map(lease -> wrap(request, lease));
        }

        public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
            offlineCalls++;
            if (offlineProbe != null) {
                offlineProbe.request = request;
                return offlineProbe;
            }
            if (sharedOffline)
                return start(request, priority, true);
            return local ? start(request, priority) : ResourceLease.missing(request);
        }

        public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
            onlineCalls++;
            return start(request, priority);
        }

        private ResourceLease start(ResourceRequest request, WorkPriority priority) {
            return start(request, priority, false);
        }

        private ResourceLease start(ResourceRequest request, WorkPriority priority, boolean offline) {
            priorities.put(sourceId(request.modelId()), priority);
            var loader = FlightTestLoads.pending((ignored, dispatch) -> {
                requests.add(request);
                starts.add(sourceId(request.modelId()));
                event("start:" + marker(sourceId(request.modelId())));
                var future = new CompletableFuture<ModelRenderTargetLoader.LoadResult>() {
                    @Override
                    public boolean cancel(boolean interrupt) {
                        event("work-cancel:" + marker(sourceId(request.modelId())));
                        return super.cancel(interrupt);
                    }
                };
                future.whenComplete((outcome, error) -> event("work-terminal:" + marker(sourceId(request.modelId()))
                    + ":" + (error == null ? outcome.getClass().getSimpleName() : error.getClass().getSimpleName())));
                pending.put(sourceId(request.modelId()), future);
                return future;
            });
            var content = content(sourceId(request.modelId()));
            var key = key(request, false);
            ModelRenderTargetCache.CurrentLookup current = (identity, target, asked) -> true;
            var lease = offline ? cache.getOrStartOffline(request, content, key, (work, done) -> {
                offlineWork = work;
                loader.load(work, done);
            }, current, owner, priority) : cache.getOrStart(request, content, key, loader, current, owner, priority);
            return wrap(request, lease);
        }

        ResourceLease wrap(ResourceRequest request, ResourceLease inner) {
            interests.merge(sourceId(request.modelId()), 1, Integer::sum);
            event("acquire:" + marker(sourceId(request.modelId())));
            return new ResourceLease() {
                boolean closed;

                public ModelResourcePurpose purpose() {
                    return inner.purpose();
                }

                public AcquireResult poll() {
                    return inner.poll();
                }

                public boolean isCurrent(ResourceRequest asked) {
                    return inner.isCurrent(asked);
                }

                public void cancelPending() {
                    inner.cancelPending();
                }

                public void close() {
                    if (!closed) {
                        closed = true;
                        inner.close();
                        interests.merge(sourceId(request.modelId()), -1, Integer::sum);
                        event("release:" + marker(sourceId(request.modelId())));
                    }
                }
            };
        }

        public void reportActiveModelUse(ResourceRequest request) {}

        public void reportActiveModelFailure(ModelContent content, boolean fallback) {}

        public void close() {
            coordinator.close();
            cache.close();
            scheduler.shutdown();
            try {
                scheduler.awaitTermination();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
        }
    }

    private static final class Receiver
        implements ClientDemandCoordinator.Installation, ClientDemandCoordinator.CardDisplay, AutoCloseable {
        EntityModelDemand scope;
        ModelResourceDemand.Mode mode;
        final Fixture fixture;
        final ModelResourcePurpose purpose;
        SelectionTarget target;
        ResourceLease lease;
        ResourceRequest installed;
        boolean full;
        boolean busy;
        boolean soundInteraction;
        int soundRevocations;

        Receiver(Fixture fixture, SelectionTarget target, ModelResourcePurpose purpose) {
            this.fixture = fixture;
            this.target = target;
            this.purpose = purpose;
            mode = purpose == ModelResourcePurpose.FULL ? ModelResourceDemand.Mode.ONLINE
                : ModelResourceDemand.Mode.OFFLINE;
        }

        public ClientDemandCoordinator.Assignment assignment() {
            return new ClientDemandCoordinator.Assignment(
                fixture.resourceRequest(target.modelId(), "player", target.texture(), purpose, null), null, mode, true);
        }

        @Override
        public void setInteractive(boolean interactive) {
            if (soundInteraction && !interactive)
                soundRevocations++;
            soundInteraction = interactive;
        }

        public void activate(ModelResourceDemand.Mode next) {
            mode = next;
            if (scope == null || scope.isClosed())
                scope = fixture.coordinator.register(this);
        }

        public void deactivate() {
            if (scope != null)
                scope.close();
            close();
        }

        public boolean hasInstallation() {
            return lease != null;
        }

        public boolean matches(ResourceRequest request, boolean needsFull) {
            return lease != null && installed.equals(request) && (!needsFull || full);
        }

        public Throwable failure(ResourceRequest request) {
            return null;
        }

        public ClientDemandCoordinator.InstallationResult install(ResourceRequest request, ResourceLease candidate,
            boolean intrinsic, boolean needsFull) {
            if (busy)
                return ClientDemandCoordinator.InstallationResult.BUSY;
            close();
            lease = candidate;
            installed = request;
            full = candidate.purpose() == ModelResourcePurpose.FULL;
            fixture.event("install:" + fixture.marker(fixture.sourceId(request.modelId())));
            return ClientDemandCoordinator.InstallationResult.INSTALLED;
        }

        public void close() {
            if (lease != null) {
                lease.close();
                lease = null;
            }
        }
    }

    private static ModelRenderTarget metadataTarget(ModelId id, List<String> fields)
        throws ReflectiveOperationException {
        var store = com.elfmcys.ysm.expression.aot.TestExpressionModules.store(
            com.elfmcys.ysm.expression.aot.TestExpressionModules.create(new java.util.LinkedHashSet<>(fields)),
            Map.of());
        return new ModelRenderTarget(id, "main", new RenderTargetResources() {},
            (CommonAsset)UnsafeUtil.getUnsafe().allocateInstance(CommonAsset.class), store,
            (com.elfmcys.ysm.format.schema.model.views.ModelInfoView)UnsafeUtil.getUnsafe()
                .allocateInstance(com.elfmcys.ysm.format.schema.model.views.ModelInfoView.class));
    }

    static SelectionTarget target(int marker) {
        return new SelectionTarget(hash(marker), "main");
    }

    static ModelId hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return ModelId.fromHash(new Hash256(bytes));
    }

    static ModelContent content(ModelId id) {
        return content(id, hash(100 + Integer.parseInt(id.toString().substring(5, 7), 16)));
    }

    static ModelContent content(ModelId id, ModelId containerId) {
        try {
            var representation =
                (ModelRepresentation)UnsafeUtil.getUnsafe().allocateInstance(ModelRepresentation.class);
            var field = ModelRepresentation.class.getDeclaredField("identity");
            field.setAccessible(true);
            field.set(representation, new ModelFileIdentity(id, Hash256.parse(containerId.toString().substring(5))));
            return new ModelContent() {
                public ModelId modelId() {
                    return id;
                }

                public ModelRepresentation representation() {
                    return representation;
                }

                public ModelFileView modelFile() {
                    return null;
                }

                public ChunkDataSource chunks() {
                    return null;
                }
            };
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
