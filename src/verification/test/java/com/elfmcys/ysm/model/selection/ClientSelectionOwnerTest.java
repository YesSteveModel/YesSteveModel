package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.entity.FullSelectionEntity;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceSubject;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.storage.*;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.forge.SelectionIntentProtocolTest;
import com.elfmcys.ysm.network.protocol.*;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;
import com.elfmcys.ysm.testutil.LogCapture;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
public class ClientSelectionOwnerTest {
    private static final UUID ACCOUNT = new UUID(0, 1);
    private static final UUID OTHER_ACCOUNT = new UUID(0, 2);
    private static final SelectionTarget A = target("a"), B = target("b"), C = target("c");
    private static final SelectionTarget INTRINSIC = new SelectionTarget(null, "");
    private static final CatalogLocation P = CatalogLocation.parse("local:pack/模型.mxc");
    private static final CatalogLocation Q = CatalogLocation.parse("local:moved/模型.mxc");
    private static final CatalogLocation OTHER_ROOT = CatalogLocation.parse("global:pack/模型.mxc");
    @TempDir
    Path directory;

    private static SelectionTarget target(String name) {
        return new SelectionTarget(ModelId.parse("fixture/" + name), "main");
    }

    private static NamedRoamingSnapshot hat(float value) {
        return new NamedRoamingSnapshot(new String[] {"hat"}, new float[] {value});
    }

    @ParameterizedTest
    @CsvSource({"false,false,0,700", "false,true,0,300", "true,true,0,300", "false,false,-1000,700",
        "false,false,9223372036854775700,700"})
    void coldSelectionWaitsOnlyForTheRemainingWindowAndPreparesPreferencesDuringIt(boolean local, boolean localContent,
        long start, long window) throws Exception {
        try (var f = new Fixture(directory, local)) {
            if (localContent)
                f.localContainers.add(B.modelId());
            f.write(B, hat(7));
            f.now = start;
            f.owner.select(A);
            f.settle();
            assertEquals(A, f.current().target());
            assertEquals(1, f.installs);

            f.at(start + 1);
            f.owner.select(B);
            f.at(start + window - 1);
            f.settle();
            assertEquals(A, f.current().target());
            assertEquals(1, f.installs);
            f.at(start + window);
            assertEquals(B, f.current().target());
            assertEquals(2, f.installs);
            assertEquals(local ? 0 : 2, f.sent.size());
            assertEquals(hat(7), f.owner.roaming().snapshot(f.current().operation()));
            assertTrue(f.owner.waitingForInstallation());
            var scope = f.current().operation();
            f.owner.select(B);
            f.settle();
            assertSame(scope, f.current().operation());
            assertEquals(2, f.installs);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void latestTargetUsesThePreviousRequestButDuplicateClicksPreserveTheBase(boolean duplicate) throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.owner.select(A);
            f.settle();
            f.at(200);
            f.owner.select(B);
            f.settle();
            f.at(400);
            var target = duplicate ? B : C;
            f.owner.select(target);
            f.settle();
            var deadline = duplicate ? 700 : 900;
            f.at(deadline - 1);
            assertEquals(List.of(A), f.sent);
            f.at(deadline);
            assertEquals(List.of(A, target), f.sent);
        }
    }

    @Test
    void lateCommitStartsTheNextTargetsWindow() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.owner.select(A);
            f.settle();
            f.at(1);
            f.owner.select(B);
            f.settle();
            f.at(700);
            assertEquals(List.of(A, B), f.sent);
            f.at(702);
            f.owner.select(C);
            f.settle();
            f.at(1399);
            assertEquals(List.of(A, B), f.sent);
            f.at(1400);
            assertEquals(List.of(A, B, C), f.sent);
        }
    }

    @Test
    void becomingReadyAdmitsTheWaitingSelectionAndStartsTheNextLocalWindow() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.localContainers.add(C.modelId());
            f.owner.select(A);
            f.settle();
            f.at(200);
            f.owner.select(B);
            f.settle();
            f.at(349);
            assertEquals(List.of(A), f.sent);
            f.ready = true;
            f.at(350);
            assertEquals(List.of(A, B), f.sent);
            f.ready = false;
            f.at(400);
            f.owner.select(C);
            f.settle();
            f.at(649);
            assertEquals(List.of(A, B), f.sent);
            f.at(650);
            assertEquals(List.of(A, B, C), f.sent);
        }
    }

    @Test
    void lateMetadataLetsPreferencePreparationAndSelectionContinueAfterThePriorWindow() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.write(B, hat(9));
            f.owner.select(A);
            f.settle();
            f.at(200);
            f.metadata = false;
            f.owner.select(B);
            f.at(699);
            assertEquals(List.of(A), f.sent);
            f.metadata = true;
            f.at(800);
            assertEquals(List.of(A), f.sent);
            f.settle();
            assertEquals(List.of(A, B), f.sent);
            assertEquals(hat(9), f.lastInitial);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"directive", "forceDefault", "instance", "authority", "stale"})
    void onlyAcceptedAuthorityChangesResetTheSwitchWindow(String change) throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.owner.select(A);
            f.settle();
            var sent = f.current().intentId();
            f.at(100);
            switch (change) {
                case "directive" -> f.directive(B, sent);
                case "forceDefault" -> f.forceDefault(sent);
                case "instance" -> f.instanceId++;
                case "authority" -> f.hostAuthority = new Object();
                case "stale" -> f.directive(B, sent - 1);
                default -> throw new AssertionError(change);
            }
            f.owner.select(C);
            f.settle();
            if (change.equals("stale")) {
                assertEquals(A, f.current().target());
                f.at(700);
            }
            assertEquals(C, f.current().target());
        }
    }

    @Test
    void intrinsicAndAnOccasionalTextureChangeNeedNoWaitButQuickTextureChangesDo() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.owner.select(INTRINSIC);
            f.settle();
            f.at(100);
            f.owner.select(A);
            f.settle();
            assertEquals(List.of(INTRINSIC, A), f.sent);
            var producer = f.current().operation();
            var first = new SelectionTarget(A.modelId(), "other");
            var second = new SelectionTarget(A.modelId(), "third");
            f.at(800);
            f.owner.select(first);
            f.settle();
            assertEquals(List.of(first), f.textures);
            f.at(900);
            f.owner.select(second);
            f.at(1499);
            assertEquals(List.of(first), f.textures);
            f.at(1500);
            assertEquals(List.of(first, second), f.textures);
            assertSame(producer, f.current().operation());
        }
    }

    @Test
    void lateRestoreAfterTheOriginalDeadlineCannotCommitOrRenewOnRepeatedClick() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.ready = true;
            f.owner.select(B);
            f.owner.tick();
            f.at(29_000);
            f.owner.select(B);
            f.at(30_000);
            assertEquals(List.of(ClientSelectionOwner.FailureStage.TIMEOUT), f.failures);
            f.at(31_000);
            f.settle();
            assertNull(f.current());
            assertTrue(f.sent.isEmpty());
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
        }
    }

    @Test
    void publishedMemberWaitsForMetadataAndLateInstallationKeepsTheCommittedScope() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.metadata = false;
            f.owner.select(B);
            f.at(15_000);
            assertTrue(f.owner.isWaitingForSelectionOrInstall());
            f.at(29_000);
            f.metadata = true;
            f.sendFails = true;
            f.settle();
            assertEquals(1, f.sent.size());
            var current = f.current();
            assertEquals(B, current.target());
            assertSame(current.operation(), f.owner.roaming().scope());
            f.owner.select(B);
            f.at(30_000);
            assertFalse(f.owner.waitingForInstallation());
            assertSame(current, f.current());
            assertEquals(List.of(ClientSelectionOwner.FailureStage.TIMEOUT), f.failures);
            f.installed = current.operation();
            f.at(31_000);
            assertSame(current, f.current());
        }
    }

    @Test
    void pendingPermissionAndContainerAreRecheckedWhileNewerIntentWins() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            var original = f.current();
            f.owner.select(B);
            f.owner.tick();
            f.members.remove(B.modelId());
            f.settle();
            assertSame(original, f.current());
            f.members.put(B.modelId(), new Object());
            f.owner.select(B);
            f.owner.tick();
            f.storageStep();
            f.members.put(B.modelId(), new Object());
            f.settle();
            assertSame(original, f.current());
            f.owner.select(B);
            f.owner.tick();
            f.owner.select(C);
            f.settle();
            assertEquals(List.of(A, C), f.sent);
            f.members.remove(C.modelId());
            f.switching = false;
            f.owner.tick();
            assertEquals(0, f.revocations);
            assertEquals(0, f.forcedDefaults);
            f.settle();
            assertEquals(C, f.current().target());
            assertEquals(List.of(A, C), f.sent);
        }
    }

    @Test
    void forceDefaultSupersedesNewerPendingIntentAndRetiresTheRejectedProducer() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(B);
            f.finishInstall();
            var scope = f.current().operation();
            f.owner.select(C);
            f.owner.tick();
            f.switching = false;
            f.forceDefault(scope.intentId());
            assertNull(f.owner.roaming().scope());
            assertFalse(f.owner.roaming().adopt(scope, hat(5)));
            assertEquals(0, f.revocations);
            assertEquals(1, f.forcedDefaults);
            assertNull(f.lastModel);
            assertEquals(List.of(B), f.sent);
            f.settle();
            assertEquals(List.of(B, INTRINSIC), f.sent);
            assertTrue(f.current().intentId() > scope.intentId());
            assertTrue(f.selectionChangeWire.directiveResponse());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOlderServerDecisionLeavesTheSentChoiceAndItsProducerInstalled(boolean forceDefault) throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            var observed = f.current().intentId();
            f.write(C, hat(31));
            f.commit(C);
            f.finishInstall();
            var current = f.current();
            if (forceDefault)
                f.forceDefault(observed);
            else
                f.directive(B, observed);
            f.settle();
            assertSame(current, f.current());
            assertSame(current.operation(), f.installed);
            assertTrue(f.owner.isInstalledProducer(f, current.operation()));
            assertEquals(0, f.forcedDefaults);
            assertArrayEquals(new String[] {"hat"}, current.dictionary().names());
            assertArrayEquals(new float[] {31}, f.lastInitial.values());
            assertEquals(List.of(A, C), f.sent);

            f.forceDefault(current.intentId());
            assertFalse(f.owner.isInstalledProducer(f, current.operation()));
            assertEquals(1, f.forcedDefaults);
            f.settle();
            assertEquals(List.of(A, C, INTRINSIC), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
        }
    }

    @Test
    void aFailedSendAndAProducerResponseLeaveThePreviousActiveRequestOrder() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            var observed = f.current().intentId();
            f.sendFails = true;
            f.commit(C);
            f.sendFails = false;
            f.switching = false;
            f.directive(B, observed);
            f.settle();
            assertEquals(B, f.current().target());
            assertTrue(f.selectionChangeWire.directiveResponse());

            f.forceDefault(observed);
            f.settle();
            assertEquals(List.of(A, C, B, INTRINSIC), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
        }
    }

    @Test
    void replacementPlayerAdoptsAuthorityAndKeepsTheConnectionIntentSequence() throws Exception {
        try (var f = new Fixture(directory.resolve("first"), false);
            var replacement = new Fixture(directory.resolve("replacement"), false)) {
            f.commit(A);
            var observed = f.current().intentId();
            f.commit(C);
            var retiredIntent = f.current().intentId();
            f.activePlayer = replacement;
            f.instanceId++;
            f.owner.tick();
            assertNull(f.current());
            assertNull(replacement.lastModel);
            f.directive(B, observed);
            f.settle();
            assertEquals(B.modelId(), replacement.lastModel);
            assertTrue(f.current().intentId() > retiredIntent);
            assertEquals(List.of(A, C, B), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
            assertEquals(2, f.selectionChangeWire.playerInstanceId().orElseThrow());

            var producer = f.current();
            f.owner.directive(C, 1, Long.MAX_VALUE);
            f.owner.forceDefault(replacement.entityId(), 1, Long.MAX_VALUE);
            f.settle();
            assertSame(producer, f.current());
            assertEquals(B.modelId(), replacement.lastModel);
            assertEquals(0, replacement.forcedDefaults);

            f.hostAuthority = new Object();
            f.directive(A, 0);
            f.settle();
            assertEquals(1, f.current().intentId());
        }
    }

    @Test
    void intrinsicDirectiveEchoesTheCommittedOverrideWhileActiveIntrinsicUsesAnEmptyTexture() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.switching = false;
            var override = new SelectionTarget(null, "server-texture");
            f.owner.select(override);
            f.settle();
            assertTrue(f.sent.isEmpty());

            f.owner.select(INTRINSIC);
            f.settle();
            assertEquals(List.of(INTRINSIC), f.sent);
            assertFalse(f.selectionChangeWire.directiveResponse());

            f.directive(override, f.current().intentId());
            f.settle();
            assertEquals(List.of(INTRINSIC, override), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
            var completed = SelectionCodec.read(f.selectionChangeWire.selectionUnsafe(), null);
            assertTrue(completed.model().isIntrinsicDefault());
            assertEquals(override.texture(), completed.texture());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void earlyDirectiveSurvivesPublicationAndUiTimeoutWithoutReusingTheOldProducer(boolean activationFails)
        throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            f.finishInstall();
            var old = f.current().operation();
            f.members.remove(A.modelId());
            f.members.remove(B.modelId());
            f.switching = false;
            f.settle();
            assertSame(old, f.current().operation());
            assertSame(old, f.installed);
            assertEquals(0, f.forcedDefaults);
            assertEquals(List.of(A), f.sent);
            assertFalse(f.selectionChangeWire.directiveResponse());

            var target = new SelectionTarget(B.modelId(), "deleted");
            f.write(B, hat(23));
            f.directive(target, old.intentId());
            f.owner.select(C);
            assertFalse(f.owner.isInstalledProducer(f, old));
            assertNull(f.owner.roaming().scope());
            assertSame(old, f.installed);
            assertEquals(target, f.owner.authority());
            f.at(30_001);
            assertEquals(List.of(ClientSelectionOwner.FailureStage.TIMEOUT), f.failures);
            assertFalse(f.owner.isWaitingForSelectionOrInstall());

            f.members.put(B.modelId(), new Object());
            f.metadata = false;
            f.settle();
            assertEquals(List.of(A), f.sent);
            assertSame(old, f.installed);
            if (activationFails) {
                f.members.put(A.modelId(), new Object());
                f.directiveDenials.put(B.modelId(), "metadata activation failed");
                f.settle();
                assertEquals(1, f.forcedDefaults);
                assertNull(f.lastModel);
                assertEquals(List.of(A), f.sent);
                assertEquals(target, f.owner.authority());
                assertNull(f.current());
                f.directiveDenials.clear();
            }

            f.metadata = true;
            f.settle();
            assertEquals(List.of(A, target), f.sent);
            assertEquals(target, f.current().target());
            assertEquals(activationFails ? 1 : 0, f.forcedDefaults);
            assertTrue(f.selectionChangeWire.directiveResponse());
            var received = SelectionCodec.read(f.selectionChangeWire.selectionUnsafe(), null);
            assertEquals(target.identity(), received.model());
            assertEquals(target.texture(), received.texture());
            assertArrayEquals(new String[] {"hat"}, received.dictionary().names());
            assertArrayEquals(new float[] {23}, received.roaming().snapshot().values());
        }
    }

    @Test
    void businessConnectionRequiresAnAppliedPlayerBindingAndRetiresPendingWorkOnRebind() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.playerAccount = null;
            f.activePlayer = null;
            f.owner.directive(A, 1, 0);
            assertTrue(f.sent.isEmpty());
            f.playerAccount = ACCOUNT;
            f.activePlayer = f;
            f.settle();
            assertTrue(f.sent.isEmpty());
            f.directive(A, 0);
            f.settle();
            assertEquals(List.of(A), f.sent);

            f.metadata = false;
            f.directive(B, 0);
            f.owner.tick();
            f.hostAuthority = new Object();
            f.metadata = true;
            f.settle();
            assertEquals(List.of(A), f.sent);
            assertNull(f.current());
        }
    }

    @Test
    void retiringTheLiveProtocolKeepsTheCurrentPlayerManagedWithoutResponding() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            f.finishInstall();
            f.metadata = false;
            f.directive(B, f.current().intentId());
            f.owner.tick();
            f.hostAuthority = null;
            f.owner.businessRetired();
            assertEquals(0, f.revocations);
            assertEquals(1, f.forcedDefaults);
            assertNull(f.lastModel);
            assertEquals(INTRINSIC, f.owner.authority());
            f.metadata = true;
            f.settle();
            assertEquals(List.of(A), f.sent);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newerDirectiveOrAdmittedUserSelectionSupersedesAnOlderPendingDirective(boolean clientInitiated)
        throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            var observed = f.current().intentId();
            f.directive(B, observed);
            f.owner.tick();
            f.storageStep();
            f.join = () -> {
                if (clientInitiated)
                    f.owner.select(C);
                else
                    f.directive(C, observed);
            };
            f.settle();
            assertEquals(List.of(A, C), f.sent);
            assertEquals(C, f.current().target());
            assertEquals(!clientInitiated, f.selectionChangeWire.directiveResponse());
        }
    }

    @Test
    void clearCreatesBarrierBeforeNewWritesAndHistoricalClearLeavesCurrentScopeAlone() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.write(A, hat(1));
            f.write(B, hat(9));
            f.commit(A);
            var previous = f.current().operation();
            assertEquals(hat(1), f.lastInitial);
            f.owner.clear(A.identity());
            f.owner.tick();
            var cleared = f.current().operation();
            assertTrue(cleared.intentId() > previous.intentId());
            assertEquals(hat(+0F), f.lastInitial);
            assertTrue(f.owner.roaming().persistable(cleared));
            assertFalse(f.owner.roaming().adopt(previous, hat(3)));
            assertTrue(f.owner.roaming().adopt(cleared, hat(2)));
            f.settle();
            assertEquals(hat(2), f.read(A, "hat"));
            f.owner.clear(B.identity());
            f.settle();
            assertEquals(0, f.read(B, "hat").names().length);
            assertSame(cleared, f.current().operation());
            assertEquals(2, f.sent.size());
            assertEquals(List.of(true, true), f.clears);
        }
    }

    @ParameterizedTest
    @CsvSource({"false, true", "true, true", "false, false", "true, false"})
    void historicalClearPreservesPendingSelectionAndItsReadPosition(boolean metadataReady, boolean clearPendingKey)
        throws Exception {
        var history = clearPendingKey ? B : C;
        try (var f = new Fixture(directory, false)) {
            f.commit(B);
            f.commit(A);
            f.finishInstall();
            f.write(B, hat(7));
            f.write(C, hat(9));
            var previous = f.current();

            f.metadata = metadataReady;
            f.owner.select(B);
            f.at(29_999);
            assertTrue(f.owner.isWaitingForSelectionOrInstall());
            assertSame(previous, f.current());
            f.owner.clear(history.identity());
            assertTrue(f.owner.isWaitingForSelectionOrInstall());
            f.owner.select(B);
            f.metadata = true;
            f.settle();

            assertEquals(B, f.current().target());
            assertEquals(previous.intentId() + 1, f.current().intentId());
            assertEquals(List.of(B, A, B), f.sent);
            if (clearPendingKey && !metadataReady)
                assertEquals(0, f.lastInitial.names().length);
            else
                assertEquals(hat(7), f.lastInitial);
            assertEquals(List.of(true), f.clears);
            assertTrue(f.owner.waitingForInstallation());
            f.at(30_000);
            assertEquals(List.of(ClientSelectionOwner.FailureStage.TIMEOUT), f.failures);
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertEquals(List.of(B, A, B), f.sent);
        }
        try (var reopened = new Fixture(directory, false)) {
            assertEquals(0, reopened.read(history, "hat").names().length);
            assertEquals(clearPendingKey ? hat(9) : hat(7), reopened.read(clearPendingKey ? C : B, "hat"));
        }
    }

    @Test
    void disabledRoamingReportsKeepTheSelectionDictionaryAndAllowAnimationOnlyUpdates() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.syncRoaming = false;
            f.write(A, hat(3));
            f.commit(A);
            assertEquals(hat(3), f.lastInitial);
            assertEquals(List.of("hat"), Arrays.asList(f.current().dictionary().names()));
            f.sample = hat(5);
            f.finishInstall();
            assertTrue(f.reports.isEmpty());
            f.owner.reportAnimation(f.player(), f.current().operation(), "wave");
            f.owner.tick();
            assertEquals(1, f.reports.size());
            var report = f.reports.get(0);
            assertEquals(f.current().intentId(), report.intentId());
            assertTrue(report.state().hasAnimation());
            assertFalse(report.state().hasRoaming());
        }
    }

    @Test
    void onlyTheInstalledSelectionSuppliesPlaybackAndStopReports() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.sample = hat(0);
            f.commit(A);
            f.finishInstall();
            var player = f.player();
            var a = f.current();
            f.owner.reportAnimation(player, a.operation(), "a_dance");
            f.owner.tick();
            assertAnimationReport(f, a.intentId(), "a_dance");

            f.commit(B);
            var b = f.current();
            f.owner.reportAnimation(player, a.operation(), "retained_a");
            f.owner.reportAnimation(player, b.operation(), "uninstalled_b");
            assertFalse(f.owner.isInstalledProducer(player, a.operation()));
            f.owner.tick();
            assertTrue(f.reports.isEmpty());
            f.finishInstall();
            assertTrue(f.reports.isEmpty());

            f.owner.reportAnimation(player, a.operation(), "roulette_a");
            f.owner.tick();
            assertTrue(f.reports.isEmpty());
            assertTrue(f.owner.isInstalledProducer(player, b.operation()));
            f.owner.reportAnimation(player, b.operation(), "b_dance");
            f.owner.tick();
            assertAnimationReport(f, b.intentId(), "b_dance");

            // Advance past the negotiated delta interval before checking for an unwanted stop.
            Thread.sleep(60);
            f.owner.reportAnimation(player, a.operation(), "");
            f.owner.tick();
            assertTrue(f.reports.isEmpty());
            var producer = new FrameEffects.Producer(() -> player.installedForSelection(b.operation()),
                args -> fail("Unexpected script event"), () -> f.owner.reportAnimation(player, b.operation(), ""));
            try (var frame = FrameEffects.open()) {
                producer.animationStopped();
                assertTrue(f.reports.isEmpty());
            }
            f.owner.tick();
            assertAnimationReport(f, b.intentId(), "");
        }
    }

    @Test
    void rejectsSourcesFromAReplacedPlayerOrConnectionAtAdoption() throws Exception {
        try (var original = new Fixture(directory.resolve("original"), false);
            var replacement = new Fixture(directory.resolve("replacement"), false)) {
            original.sample = replacement.sample = hat(0);
            original.commit(A);
            original.finishInstall();
            var player = original.player();
            var operation = original.current().operation();
            assertEquals(replacement.player().entityId(), player.entityId());
            assertEquals(replacement.account(), original.account());

            original.activePlayer = replacement.player();
            original.owner.reportAnimation(player, operation, "old_entity");
            assertFalse(original.owner.isInstalledProducer(player, operation));
            original.activePlayer = player;
            original.owner.tick();
            assertTrue(original.reports.isEmpty());

            try (var frame = FrameEffects.open()) {
                FrameEffects.publish(() -> {
                    assertFalse(original.owner.isInstalledProducer(player, operation));
                    original.owner.reportAnimation(player, operation, "old_connection");
                });
                original.hostAuthority = new Object();
            }
            original.hostAuthority = original;
            original.owner.tick();
            assertTrue(original.reports.isEmpty());

            original.owner.close();
            replacement.commit(B);
            replacement.finishInstall();
            var b = replacement.current();
            assertEquals(1L, b.intentId());
            assertNotSame(operation, b.operation());
            replacement.owner.reportAnimation(player, operation, "retired_connection");
            replacement.owner.tick();
            assertTrue(replacement.reports.isEmpty());
            replacement.owner.reportAnimation(replacement.player(), b.operation(), "b_dance");
            replacement.owner.tick();
            assertAnimationReport(replacement, b.intentId(), "b_dance");
        }
    }

    private static void assertAnimationReport(Fixture fixture, long intent, String animation) throws Exception {
        assertEquals(1, fixture.reports.size());
        var message = fixture.reports.remove(0);
        var spec = ProtocolMessages.REGISTRY.find(message.getClass()).orElseThrow();
        try (var bytes = ProtocolBuffer.serialize(message); var empty = ArrayBuffer.allocate(0);
            var outgoing = FrameCodec.encode(spec.id(), bytes, empty);
            var frame = FrameCodec.decode(outgoing.bytes(), id -> id == 10)) {
            assertEquals(10, frame.messageId());
            assertEquals(0, frame.attachment().size());
            var report = ProtocolBuffer.parse(frame.protobuf(), SelectionStateSyncProto::parseFrom);
            assertEquals(42, report.entityId());
            assertEquals(intent, report.intentId());
            assertTrue(report.state().hasAnimation());
            assertFalse(report.state().hasRoaming());
            var state = report.state().animationUnsafe();
            if (animation.isEmpty()) {
                assertTrue(state.hasStopped());
                assertTrue(state.stopped());
            } else {
                assertEquals(animation, state.animationId());
            }
        }
    }

    @Test
    void joinCapturesLastWriteAndChangedLayoutOnlyUpdatesDeclaredFields() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.write(A, hat(1));
            f.commit(A);
            f.finishInstall();
            var first = f.current();
            f.join = () -> assertTrue(f.owner.roaming().adopt(first.operation(), hat(8)));
            f.owner.select(A);
            f.owner.tick();
            assertEquals(hat(8), f.lastInitial);
            assertTrue(f.current().intentId() > first.intentId());
            f.finishInstall();
            f.members.put(A.modelId(), new Object());
            f.layout = List.of("cape");
            f.owner.select(A);
            f.settle();
            assertEquals(0, f.lastInitial.names().length);
            assertTrue(f.owner.roaming().persistable(f.current().operation()));
            var cape = new NamedRoamingSnapshot(new String[] {"cape"}, new float[] {3});
            assertTrue(f.owner.roaming().adopt(f.current().operation(), cape));
            assertEquals(cape, f.read(A, "cape"));
            assertEquals(hat(8), f.read(A, "hat"));
            assertEquals(0, f.readFailures);
        }
    }

    private void setStoredBits(long value) throws Exception {
        var path = directory.resolve(com.elfmcys.ysm.testutil.StorageFiles.PREFERENCES);
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path); var sql = db.createStatement()) {
            sql.execute("PRAGMA ignore_check_constraints=ON");
            assertEquals(1, sql.executeUpdate("UPDATE roaming_value SET value_bits=" + value + " WHERE name='hat'"));
        }
    }

    @Test
    void reportsFailedQueryBeforeSelectionAdoptionAndKeepsEmptySuccessPersistable() throws Exception {
        try (var log = new LogCapture(YesSteveModel.LOGGER); var diagnostics = new TraceTestScope();
            var f = new Fixture(directory, false, null, diagnostics.client()::context)) {
            diagnostics.client().set(TraceCategory.ANIMATION, true);
            f.write(A, hat(8));
            setStoredBits(0x7f800000);
            f.layout = List.of("cape");
            f.ready = true;
            f.owner.select(A);
            f.owner.tick();
            f.storageStep();
            assertNull(f.current());
            assertEquals(1, roamingQueryErrors(log, A));

            f.commit(B);
            assertEquals(List.of(B), f.sent);
            assertEquals(0, f.lastInitial.names().length);
            assertTrue(f.owner.roaming().persistable(f.current().operation()));
            setStoredBits(Float.floatToRawIntBits(8F));
            assertEquals(hat(8), f.read(A, "hat"));
            assertEquals(1, roamingQueryErrors(log, A));
            assertEquals(0, roamingQueryErrors(log, B));
            assertEquals(0, f.readFailures);
            assertTrue(log.events().stream()
                .noneMatch(event -> event.getMessage().getFormattedMessage().contains("result=temporary_zero")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRoamingRestoreReportsOnlyTheBaselineActuallyAdopted(boolean followPlayer) throws Exception {
        try (var trace = new TraceTestScope(); var log = new LogCapture(YesSteveModel.LOGGER)) {
            var client = trace.client();
            var player = new TraceSubject();
            var context = client.context().withSubject(player, false);
            if (followPlayer)
                client.panelTarget(player);
            try (var f = new Fixture(directory, false, null, () -> context)) {
                f.write(A, hat(8));
                setStoredBits(0x7f800000);
                f.layout = List.of("cape");
                f.commit(A);
                assertArrayEquals(new float[] {0F}, f.lastInitial.values());
                assertFalse(f.owner.roaming().persistable(f.current().operation()));
                assertEquals(1, roamingQueryErrors(log, A));
                assertEquals(0, f.readFailures);

                f.sample = new NamedRoamingSnapshot(new String[] {"cape"}, new float[] {2F});
                f.finishInstall();
                assertEquals(1, f.reports.size());
                assertEquals(2F, f.reports.get(0).state().roamingUnsafe().values_().getFloat(0));
                assertTrue(f.owner.roaming().adopt(f.current().operation(), f.sample));
                f.settle();
                setStoredBits(Float.floatToRawIntBits(8F));
                assertEquals(hat(8), f.read(A, "hat"));

                trace.flush();
                assertEquals(followPlayer ? 1 : 0, trace.events().stream()
                    .filter(event -> event.getLevel() == Level.INFO).filter(event -> event.getMessage()
                        .getFormattedMessage().contains("result=temporary_zero persistable=false reason=CONTENT"))
                    .count());
                assertEquals(followPlayer ? 1 : 0, trace.count(Level.INFO, "local_state_sent"));
                assertEquals(followPlayer ? 1 : 0, trace.count(Level.INFO, "sent_state_vals"));
            }
        }
    }

    @Test
    void compatibleTextureRetiresPendingIntentWithoutRenumberingProducer() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            f.owner.select(B);
            f.owner.tick();
            var first = f.current();
            var texture = new SelectionTarget(A.modelId(), "other");
            f.owner.select(texture);
            f.settle();
            assertEquals(first.intentId(), f.current().intentId());
            assertSame(first.operation(), f.current().operation());
            assertSame(first.dictionary(), f.current().dictionary());
            assertEquals(List.of(A), f.sent);
            assertEquals(List.of(texture), f.textures);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelCardSendsRememberedTextureAlongsideInitialRoamingAfterReopen(boolean local) throws Exception {
        var preferred = new SelectionTarget(A.modelId(), "深蓝");
        try (var f = new Fixture(directory, local)) {
            f.commit(A);
            f.commit(preferred);
            f.write(A, hat(7));
            if (!local)
                assertEquals(List.of(preferred), f.textures);
        }
        try (var f = new Fixture(directory, false)) {
            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();
            assertEquals(List.of(preferred), f.sent);
            var state = f.selectionChangeWire.selectionUnsafe().stateUnsafe();
            assertEquals(preferred.texture(), state.textureIdUnsafe());
            assertEquals(7F, state.roamingUnsafe().values_().getFloat(0));
        }
    }

    @Test
    void pendingTextureReadCannotOverrideNewAccountOrServerDirective() throws Exception {
        try (var f = new Fixture(directory, false)) {
            var preferred = "remembered";
            assertTrue(
                PreferenceTestDriver.await(f.store, f.store.writeTexture(ACCOUNT, A.modelId(), preferred)).committed());
            f.owner.selectModel(A.modelId(), A.texture());
            f.owner.tick();
            f.playerAccount = OTHER_ACCOUNT;
            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();
            assertEquals(List.of(A), f.sent);

            f.playerAccount = ACCOUNT;
            f.owner.selectModel(A.modelId(), A.texture());
            f.owner.tick();
            var assigned = new SelectionTarget(A.modelId(), "assigned");
            f.directive(assigned, 0);
            f.settle();
            assertEquals(assigned, f.sent.get(1));
            assertTrue(f.selectionChangeWire.directiveResponse());

            f.ready = true;
            var assignment = f.current();
            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();
            assertEquals(List.of(new SelectionTarget(A.modelId(), preferred)), f.textures);
            assertEquals(assignment.intentId(), f.current().intentId());
            assertSame(assignment.operation(), f.current().operation());
        }
    }

    @Test
    void unavailableRememberedTextureFallsBackAndPreservesThePreference() throws Exception {
        try (var f = new Fixture(directory, false)) {
            assertTrue(
                PreferenceTestDriver.await(f.store, f.store.writeTexture(ACCOUNT, A.modelId(), "deleted")).committed());
            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();
            assertEquals(List.of(A), f.sent);
            assertEquals(List.of("deleted"),
                PreferenceTestDriver.await(f.store, f.store.readTexture(ACCOUNT, A.modelId())).rows());
        }
    }

    @Test
    void explicitlyChoosingTheInstallingTextureRemembersItWithoutReplacingTheProducer() throws Exception {
        try (var f = new Fixture(directory, false)) {
            var assigned = new SelectionTarget(A.modelId(), "assigned");
            f.directive(assigned, 0);
            f.settle();
            assertTrue(f.owner.waitingForInstallation());
            var selection = f.current();

            f.owner.select(assigned);
            f.settle();

            assertSame(selection, f.current());
            assertEquals(List.of(assigned), f.sent);
            assertTrue(f.textures.isEmpty());
            assertEquals(List.of(assigned.texture()),
                PreferenceTestDriver.await(f.store, f.store.readTexture(ACCOUNT, A.modelId())).rows());
        }
    }

    @Test
    void modelCardClickAfterPublicationReplacementStartsPreparationForTheNewMember() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.ready = true;
            f.owner.selectModel(A.modelId(), A.texture());
            f.owner.tick();
            f.members.put(A.modelId(), new Object());

            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();

            assertEquals(List.of(A), f.sent);
            assertTrue(f.failures.isEmpty());
        }
    }

    @Test
    void currentMetadataQualifiesRememberedTextureBeforeAStaleCardDefault() throws Exception {
        try (var f = new Fixture(directory, false)) {
            var preferred = new SelectionTarget(A.modelId(), "remembered");
            assertTrue(PreferenceTestDriver
                .await(f.store, f.store.writeTexture(ACCOUNT, A.modelId(), preferred.texture())).committed());

            f.owner.selectModel(A.modelId(), "deleted");
            f.settle();

            assertEquals(List.of(preferred), f.sent);
            f.owner.selectModel(B.modelId(), "deleted");
            f.ready = true;
            f.settle();
            assertEquals(List.of(preferred, new SelectionTarget(B.modelId(), "")), f.sent);
            assertTrue(f.failures.isEmpty());
        }
    }

    @Test
    void fullFailureEndsCommittedFeedbackAndKeepsTheProducer() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.write(A, hat(7));
            f.layout = IntStream.range(0, 127).mapToObj(i -> "a" + i)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            f.layout.add("hat");
            f.commit(A);
            assertEquals(128, f.current().dictionary().size());
            var scope = f.current().operation();
            f.installFailure = new IllegalStateException("FULL CONTENT");
            f.owner.tick();
            assertEquals(List.of(ClientSelectionOwner.FailureStage.INSTALLATION), f.failures);
            assertFalse(f.owner.waitingForInstallation());
            assertSame(scope, f.owner.roaming().scope());
            assertEquals(hat(7), f.read(A, "hat"));
            assertTrue(f.overflowWarnings.isEmpty());
        }
    }

    @Test
    void compatibleTextureBeforeConfirmationAndLastJoinedZeroBecomeOneFreshFullSelection() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.write(A, hat(5));
            f.commit(A);
            var original = f.current();
            assertFalse(f.reset());
            f.finishInstall();
            var blue = new SelectionTarget(A.modelId(), "blue");
            f.commit(blue);
            assertSame(original.operation(), f.current().operation());
            assertFalse(f.owner.confirmReset(f, original.operation(), 2));
            f.ready = false;
            assertTrue(f.reset());
            assertFalse(f.reset());
            f.at(699);
            assertEquals(List.of(A), f.sent);
            f.join = () -> assertTrue(f.owner.roaming().adopt(original.operation(), hat(0)));
            f.at(700);
            assertEquals(List.of(blue), f.textures);
            assertEquals(List.of(A, blue), f.sent);
            assertFalse(f.selectionChangeWire.directiveResponse());
            var wire = SelectionCodec.read(f.selectionChangeWire.selectionUnsafe(), null);
            assertEquals("blue", wire.texture());
            assertEquals("", wire.animation());
            assertEquals(0F, wire.roaming().snapshot().values()[0]);
            assertTrue(wire.intentId() > original.intentId());
            assertNotSame(original.operation(), f.current().operation());
            assertFalse(f.owner.confirmReset(f, original.operation(), 1));
            f.finishInstall();
            assertFalse(f.owner.confirmReset(f, original.operation(), 1));
            assertEquals(2, f.sent.size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"generation", "permission", "member", "installation", "texture", "choice", "same",
        "connection", "instance"})
    void resetRechecksItsOwnInstallationWithoutCancellingTheWinner(String change) throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            f.finishInstall();
            var original = f.current();
            var blue = new SelectionTarget(A.modelId(), "blue");
            assertTrue(f.reset());
            f.join = () -> {
                switch (change) {
                    case "generation" -> f.generation++;
                    case "permission" -> f.switching = false;
                    case "member" -> f.members.put(A.modelId(), new Object());
                    case "installation" -> f.installed = null;
                    case "texture" -> f.owner.select(blue);
                    case "choice" -> f.owner.select(B);
                    case "same" -> {
                        f.generation++;
                        f.owner.select(A);
                    }
                    case "connection" -> f.hostAuthority = new Object();
                    case "instance" -> f.instanceId++;
                }
            };
            f.owner.tick();
            assertEquals(List.of(A), f.sent);
            assertSame(original, f.current());
            f.settle();
            switch (change) {
                case "choice" -> assertEquals(List.of(A, B), f.sent);
                case "same" -> assertEquals(List.of(A, A), f.sent);
                case "texture" -> {
                    assertEquals(List.of(blue), f.textures);
                    assertSame(original.operation(), f.current().operation());
                    assertEquals(List.of(A), f.sent);
                }
                default -> assertEquals(List.of(A), f.sent);
            }
        }
    }

    @Test
    void aPendingChoiceAndEvenAnUnadvertisedDirectiveKeepPriorityOverReset() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.commit(A);
            f.finishInstall();
            var original = f.current();
            f.owner.select(B);
            assertFalse(f.reset());
            f.settle();
            assertEquals(List.of(A, B), f.sent);
            f.finishInstall();
            f.directiveDenials.put(C.modelId(), "revoked");
            f.directive(C, f.current().intentId());
            f.owner.tick();
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertFalse(f.owner.confirmReset(f, original.operation(), 1));
            f.directiveDenials.clear();
            f.settle();
            assertEquals(List.of(A, B, C), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localAndFailedSendsStillReinstallWithAnEmptyTextureOverride(boolean local) throws Exception {
        try (var f = new Fixture(directory, local)) {
            var target = new SelectionTarget(A.modelId(), "");
            f.commit(target);
            f.finishInstall();
            var previous = f.current();
            f.sendFails = true;
            assertTrue(f.reset());
            f.owner.tick();
            assertNotSame(previous.operation(), f.current().operation());
            assertEquals(target, f.current().target());
            assertEquals(local ? List.of() : List.of(target, target), f.sent);
            assertTrue(f.textures.isEmpty());
        }
    }

    public static void verifyResetOverflow(Path directory, List<String> layout) throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.layout = layout;
            f.commit(A);
            f.finishInstall();
            var sample = new NamedRoamingSnapshot(new String[] {"a127", "a128"}, new float[] {7, 8});
            f.sample = sample;
            f.owner.tick();
            var delta = f.reports.get(0).state().roamingUnsafe();
            assertEquals(1, delta.ids().size());
            assertEquals(127, delta.ids().getInt(0));
            assertEquals(7, delta.values_().getFloat(0));
            assertTrue(f.owner.roaming().adopt(f.current().operation(), sample));
            assertTrue(f.reset());
            f.owner.tick();
            assertEquals(List.of(A, A), f.sent);
            assertEquals(sample, f.owner.roaming().snapshot(f.current().operation()));
            var wire = SelectionCodec.read(f.selectionChangeWire.selectionUnsafe(), null);
            assertArrayEquals(layout.subList(0, 128).toArray(String[]::new), wire.dictionary().names());
            assertEquals(7F, wire.roaming().snapshot().values()[127]);
            assertEquals(List.of(A, A), f.overflowWarnings);
        }
    }

    @Test
    void overflowStaysLocalAcrossSelectionReportsAndReselection() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.layout = IntStream.range(0, 130).mapToObj(i -> "field%03d".formatted(i)).toList();
            var names = new String[] {"field127", "field128", "field129"};
            var initial = new NamedRoamingSnapshot(names, new float[] {-0F, 5F, 4F});
            f.write(A, initial);
            f.commit(A);
            assertEquals(List.of(A), f.overflowWarnings);
            assertTrue(f.failures.isEmpty());
            assertEquals(initial, f.owner.roaming().snapshot(f.current().operation()));
            var wire = SelectionCodec.read(f.selectionChangeWire.selectionUnsafe(), null);
            assertArrayEquals(f.layout.subList(0, 128).toArray(String[]::new), wire.dictionary().names());
            assertEquals(-0F, wire.roaming().snapshot().values()[127]);

            f.sample = new NamedRoamingSnapshot(names, new float[] {-0F, 9F, 8F});
            f.finishInstall();
            assertTrue(f.reports.isEmpty());
            f.sample = new NamedRoamingSnapshot(names, new float[] {6F, 9F, 8F});
            f.owner.tick();
            assertEquals(1, f.reports.size());
            var delta = f.reports.get(0).state().roamingUnsafe();
            assertEquals(1, delta.ids().size());
            assertEquals(127, delta.ids().getInt(0));
            assertEquals(6F, delta.values_().getFloat(0));
            assertTrue(f.owner.roaming().adopt(f.current().operation(), f.sample));
            f.commit(A);
            assertEquals(f.sample, f.owner.roaming().snapshot(f.current().operation()));
            assertEquals(f.sample, PreferenceTestDriver
                .await(f.store, f.store.readRoaming(ACCOUNT, A.identity(), Set.copyOf(f.layout))).rows().get(0));
            assertEquals(List.of(A, A), f.overflowWarnings);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingModelOrDeletedStoredTextureUsesIntrinsicScopeAndKeepsRememberedIntent(boolean missingModel)
        throws Exception {
        try (var f = new Fixture(directory, true)) {
            var remembered = new PlayerPreferences.LocalSelection(A.identity(), missingModel ? "main" : "deleted");
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, remembered));
            if (missingModel)
                f.members.remove(A.modelId());
            f.write(A, hat(3));
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            assertEquals(INTRINSIC.identity(), f.current().operation().identity());
            assertTrue(f.owner.roaming().adopt(f.current().operation(), hat(6)));
            assertEquals(remembered, PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0));
            assertEquals(hat(3), f.read(A, "hat"));
            f.ready = true;
            f.directive(B, 0);
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            assertEquals(remembered, PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0));
            f.owner.select(C);
            f.settle();
            assertEquals(C.identity(),
                PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0).identity());
            assertTrue(f.sent.isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"ID, true", "ID, false", "ADDRESS, true", "ADDRESS, false", "NEITHER, true"})
    void restoresByIdBeforeUsingTheSavedAddressAndCommitsWithoutWorldFrames(FirstPublication first,
        boolean textureSurvives) throws Exception {
        var model = SelectionCatalogFixture.openModel(directory.resolve("asset"), P);
        PlayerPreferences.LocalSelection expected;
        try (var metadata = model.representation(); var f = new Fixture(directory, true)) {
            var oldTexture =
                textureSurvives ? model.modelFile().getPlayer().getTextureNames().iterator().next() : "unavailable";
            var saved = new PlayerPreferences.LocalSelection(A.identity(), oldTexture, P);
            var old = SelectionCatalogFixture.record(A.modelId(), Q);
            var replacement = SelectionCatalogFixture.record(model, P);
            var otherRoot = SelectionCatalogFixture.record(C.modelId(), OTHER_ROOT);
            var recovered = new SelectionTarget(model.modelId(), textureSurvives ? oldTexture : "");
            expected = new PlayerPreferences.LocalSelection(recovered.identity(), recovered.texture(), P);
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            f.write(A, hat(3));
            f.write(recovered, hat(7));
            f.ready = true;

            if (first == FirstPublication.ID) {
                f.publish(old, replacement, otherRoot);
                f.settle();
                assertEquals(new SelectionTarget(A.modelId(), oldTexture), f.current().target());
                assertEquals(saved, PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0));
            } else if (first == FirstPublication.NEITHER) {
                f.publish(otherRoot);
                f.settle();
                assertEquals(INTRINSIC, f.current().target());
            }
            f.publish(replacement, otherRoot);
            f.settle();
            assertEquals(recovered, f.current().target());
            assertEquals(hat(7), f.owner.roaming().snapshot(f.current().operation()));
            assertNull(f.installed);
            f.publish(old, replacement, otherRoot);
            f.settle();
            assertEquals(recovered, f.current().target());
            assertTrue(f.sent.isEmpty());
        }
        assertEquals(expected, readReopened(ACCOUNT));
    }

    private enum FirstPublication {
        ID, ADDRESS, NEITHER
    }

    @Test
    void deviceRefusalPreservesMovedIdentityAndOnlyActualRemovalCanCommitTheReplacement() throws Exception {
        var replacement = SelectionCatalogFixture.openModel(directory.resolve("replacement"), P);
        var saved = new PlayerPreferences.LocalSelection(A.identity(), A.texture(), P);
        try (var metadata = replacement.representation(); var f = new Fixture(directory, true)) {
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            f.ready = true;
            f.settle();
            assertEquals(A, f.current().target());
            var oldPosition = SelectionCatalogFixture.record(replacement, P);
            f.directiveDenials.put(A.modelId(), "device");
            f.publish(SelectionCatalogFixture.record(A.modelId(), Q), oldPosition);
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            assertFalse(f.owner.permitsSelectionOf(A));
            assertEquals(saved, PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0));
            f.directiveDenials.clear();
            f.owner.textureLimitChanged();
            f.settle();
            assertEquals(A, f.current().target());
            f.directiveDenials.put(A.modelId(), "device");
            f.owner.textureLimitChanged();
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            assertEquals(saved, PreferenceTestDriver.await(f.store, f.store.readSelection(ACCOUNT)).rows().get(0));
            f.publish(oldPosition);
            f.settle();
            assertEquals(replacement.modelId(), f.current().target().modelId());
            assertTrue(f.sent.isEmpty());
        }
        assertEquals(PublishedModelId.model(replacement.modelId()), readReopened(ACCOUNT).identity());
    }

    @Test
    void blockedUserRequestAndDirectiveConcludeOnceWithoutSendingOrDiscardingAuthority() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.metadata = false;
            f.owner.selectModel(A.modelId(), A.texture());
            f.settle();
            assertTrue(f.owner.isWaitingForSelectionOrInstall());
            f.metadata = true;
            f.directiveDenials.put(A.modelId(), "device");
            f.settle();
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertFalse(f.owner.permitsSelectionOf(A));
            f.owner.select(A);
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            f.directive(A, 0);
            f.settle();
            f.at(30_001);
            assertEquals(A, f.owner.authority());
            assertNull(f.current());
            assertEquals(1, f.forcedDefaults);
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertEquals(Collections.nCopies(3, ClientSelectionOwner.FailureStage.PREPARATION), f.failures);
            assertTrue(f.sent.isEmpty());
            f.directiveDenials.clear();
            f.owner.textureLimitChanged();
            f.settle();
            assertEquals(List.of(A), f.sent);
            assertTrue(f.selectionChangeWire.directiveResponse());
            assertEquals(3, f.failures.size());
        }
    }

    @Test
    void changingDeviceWhileInstallingAnAcceptedDirectiveDoesNotStartAnotherSelection() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.directive(A, 0);
            f.settle();
            var accepted = f.current();
            assertTrue(f.owner.waitingForInstallation());
            f.directiveDenials.put(A.modelId(), "device");
            f.owner.textureLimitChanged();
            f.settle();
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertEquals(A, f.owner.authority());
            assertSame(accepted, f.current());
            f.directiveDenials.put(A.modelId(), "policy");
            f.owner.textureLimitChanged();
            f.at(31_000);
            assertFalse(f.owner.permitsSelectionOf(A));
            f.directiveDenials.clear();
            f.settle();
            assertTrue(f.owner.permitsSelectionOf(A));
            f.finishInstall();
            assertTrue(f.owner.isInstalledProducer(f, accepted.operation()));
            assertEquals(List.of(A), f.sent);
            assertEquals(1, f.installs);
            assertEquals(List.of(ClientSelectionOwner.FailureStage.INSTALLATION), f.failures);
        }
    }

    @Test
    void newLimitAtJoinCannotCommitAReadySelection() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.ready = true;
            f.join = () -> f.directiveDenials.put(A.modelId(), "device");
            f.owner.select(A);
            f.settle();
            assertNull(f.current());
            assertFalse(f.owner.isWaitingForSelectionOrInstall());
            assertTrue(f.sent.isEmpty());
            f.commit(B);
            assertEquals(List.of(B), f.sent);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingAndCrossRootEntriesOnlyTemporarilyUseIntrinsic(boolean otherRootPresent) throws Exception {
        var saved = new PlayerPreferences.LocalSelection(A.identity(), A.texture(), P);
        try (var f = new Fixture(directory, true)) {
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            if (otherRootPresent)
                f.publish(SelectionCatalogFixture.record(C.modelId(), OTHER_ROOT));
            else
                f.publish();
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            f.catalog = new CatalogSnapshot(f.catalog.byModelId(), null, f.catalog.packs(), f.catalog.report(), true);
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
        }
        assertEquals(saved, readReopened(ACCOUNT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPendingReplacementCannotWriteAfterAnAccountChangeOrNewChoice(boolean changeAccount) throws Exception {
        var saved = new PlayerPreferences.LocalSelection(A.identity(), "", P);
        var model = SelectionCatalogFixture.openModel(directory.resolve("asset"), P);
        try (var metadata = model.representation(); var f = new Fixture(directory, true)) {
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            var other = SelectionCatalogFixture.record(C.modelId(), OTHER_ROOT);
            f.publish(other);
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            f.publish(SelectionCatalogFixture.record(model, P), other);
            f.ready = true;
            f.join = () -> {
                if (changeAccount)
                    f.playerAccount = OTHER_ACCOUNT;
                else
                    f.owner.select(C);
            };
            f.settle();
            assertEquals(C, f.current().target());
        }
        assertEquals(
            changeAccount ? saved : new PlayerPreferences.LocalSelection(C.identity(), C.texture(), OTHER_ROOT),
            readReopened(ACCOUNT));
        assertNull(readReopened(OTHER_ACCOUNT));
    }

    @Test
    void selectingTheTemporaryIntrinsicReplacesTheMissingModelIntent() throws Exception {
        var model = SelectionCatalogFixture.openModel(directory.resolve("asset"), P);
        try (var metadata = model.representation(); var f = new Fixture(directory, true)) {
            var saved = new PlayerPreferences.LocalSelection(A.identity(), A.texture(), P);
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            f.publish();
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
            f.owner.select(INTRINSIC);
            f.settle();
            f.publish(SelectionCatalogFixture.record(model, P));
            f.settle();
            assertEquals(INTRINSIC, f.current().target());
        }
        assertEquals(new PlayerPreferences.LocalSelection(INTRINSIC.identity(), ""), readReopened(ACCOUNT));
    }

    @Test
    void originalIdReturningBeforeCommitWinsOverAPendingSameAddressReplacement() throws Exception {
        var saved = new PlayerPreferences.LocalSelection(A.identity(), "", P);
        var model = SelectionCatalogFixture.openModel(directory.resolve("asset"), P);
        try (var metadata = model.representation(); var f = new Fixture(directory, true)) {
            PreferenceTestDriver.await(f.store, f.store.writeSelection(ACCOUNT, saved));
            var replacement = SelectionCatalogFixture.record(model, P);
            f.publish(replacement);
            f.ready = true;
            f.join = () -> f.publish(replacement, SelectionCatalogFixture.record(A.modelId(), Q));
            f.settle();
            assertEquals(new SelectionTarget(A.modelId(), ""), f.current().target());
        }
        assertEquals(saved, readReopened(ACCOUNT));
    }

    private PlayerPreferences.LocalSelection readReopened(UUID player) throws Exception {
        try (var work = new DatabaseWork()) {
            var store = new PlayerPreferences(directory, work);
            var result = PreferenceTestDriver.await(store, store.readSelection(player));
            assertTrue(result.succeeded(), result.toString());
            return result.rows().isEmpty() ? null : result.rows().get(0);
        }
    }

    @Test
    void corruptSecondFavouritePageNeverPublishesTheValidFirstPage() throws Exception {
        var first = ModelId.parse("fixture/m000");
        try (var token = NativeCancellation.create(); var database = NativePlayerData.open(directory, token)) {
            for (int i = 0; i < 65; i++) {
                var id = ModelId.parse(String.format(Locale.ROOT, "fixture/m%03d", i));
                assertTrue(database.putFavourite(ACCOUNT, id, true, token).committed());
            }
        }
        try (
            var db = java.sql.DriverManager
                .getConnection("jdbc:sqlite:" + directory.resolve(com.elfmcys.ysm.testutil.StorageFiles.PREFERENCES));
            var sql = db.createStatement()) {
            sql.execute("PRAGMA ignore_check_constraints=ON");
            assertEquals(1, sql.executeUpdate("UPDATE favourite SET selected=2 WHERE model_id='fixture/m064'"));
        }
        try (var f = new Fixture(directory, false)) {
            for (int i = 0; i < 10; i++) {
                f.owner.tick();
                assertFalse(f.owner.favourite(first));
                f.storageStep();
            }
            assertEquals(1, f.readFailures);
            assertTrue(PreferenceTestDriver.await(f.store, f.store.readFavourite(ACCOUNT, first)).rows().get(0));
        }
    }

    @Test
    void intentSequenceExhaustionDoesNotRetireTheLastProducer() throws Exception {
        try (var f = new Fixture(directory, false)) {
            f.owner.tick();
            var counter = ClientSelectionOwner.class.getDeclaredField("lastIntentId");
            counter.setAccessible(true);
            counter.setLong(f.owner, Long.MAX_VALUE - 1);
            f.commit(A);
            f.owner.select(B);
            f.settle();
            assertEquals(Long.MAX_VALUE, f.current().intentId());
            assertEquals(List.of(A), f.sent);
            assertEquals(List.of(ClientSelectionOwner.FailureStage.REJECTED), f.failures);
        }
    }

    public static void verifyCommittedFullFailure(Path directory, ModelId model, List<String> fields,
        List<String> expectedWireFields, FullSelectionEntity entity, boolean incompatiblePreference,
        java.util.concurrent.Callable<Throwable> fullLoad) throws Exception {
        var target = new SelectionTarget(model, "main");
        var oldField = incompatiblePreference ? "hat" : "borrowed";
        var old = new NamedRoamingSnapshot(new String[] {oldField}, new float[] {8});
        var initial = incompatiblePreference ? new NamedRoamingSnapshot(new String[0], new float[0]) : old;
        try (var log = new LogCapture(YesSteveModel.LOGGER); var f = new Fixture(directory, false, entity)) {
            f.members.put(model, new Object());
            f.layout = fields;
            f.write(target, old);
            f.owner.select(target);
            f.settle();
            var selected = f.current();
            assertEquals(target, selected.target());
            assertEquals(List.of(target), f.sent);
            assertEquals(initial, f.lastInitial);
            assertTrue(f.owner.waitingForInstallation());
            assertFalse(entity.hasInstallation());
            var wire = f.selectionChangeWire.selectionUnsafe();
            assertNotNull(wire);
            assertEquals(entity.entityId(), wire.entityId());
            var received = SelectionCodec.read(wire, null);
            assertEquals(target.identity(), received.model());
            assertEquals(target.texture(), received.texture());
            assertTrue(received.intentId() > 0);
            assertEquals(selected.intentId(), received.intentId());
            assertArrayEquals(expectedWireFields.toArray(String[]::new), received.dictionary().names());
            var roaming = wire.stateUnsafe().roamingUnsafe();
            assertEquals(expectedWireFields.size(), roaming.ids().size());
            assertEquals(expectedWireFields.size(), roaming.values_().size());
            for (int i = 0; i < roaming.ids().size(); i++) {
                assertEquals(i, roaming.ids().getInt(i));
                assertEquals(Float.floatToRawIntBits(i == 0 && !incompatiblePreference ? 8F : 0F),
                    Float.floatToRawIntBits(roaming.values_().getFloat(i)));
            }
            var failure = fullLoad.call();
            assertSame(failure, entity.modelLoadFailure());
            assertFalse(entity.installedForSelection(selected.operation()));
            var display = entity.installedTarget();
            f.owner.tick();
            assertEquals(List.of(ClientSelectionOwner.FailureStage.INSTALLATION), f.failures);
            assertFalse(f.owner.waitingForInstallation());
            assertSame(selected, f.current());
            assertSame(selected.operation(), f.owner.roaming().scope());
            assertSame(display, entity.installedTarget());
            assertEquals(initial, f.owner.roaming().snapshot(selected.operation()));
            assertTrue(f.owner.roaming().persistable(selected.operation()));
            assertEquals(0, f.readFailures);
            assertEquals(0, roamingQueryErrors(log, target));
            assertEquals(old, f.read(target, oldField));
            assertEquals(1, f.sent.size());
        }
        if (incompatiblePreference)
            try (var reopened = new Fixture(directory, false)) {
                assertEquals(old, reopened.read(target, oldField));
            }
    }

    private static long roamingQueryErrors(LogCapture log, SelectionTarget target) {
        return log.events().stream().filter(event -> event.getLevel() == Level.ERROR)
            .map(event -> event.getMessage().getFormattedMessage())
            .filter(message -> message.contains("[STORAGE] origin=client")
                && message.contains("Roaming query player=" + ACCOUNT + " model=" + target.identity())
                && message.contains("models/fixture"))
            .count();
    }

    private static final class Fixture
        implements AutoCloseable, ClientSelectionOwner.Host, ClientSelectionOwner.Player, SelectionTransportPort {
        final DatabaseWork work = new DatabaseWork();
        final PlayerPreferences store;
        final ClientSelectionOwner owner;
        final boolean local;
        Object hostAuthority = this;
        UUID playerAccount = ACCOUNT;
        CatalogSnapshot catalog;
        ClientSelectionOwner.Player activePlayer;
        final Map<ModelId, Object> members = new HashMap<>();
        final Set<ModelId> localContainers = new HashSet<>();
        final List<SelectionTarget> sent = new ArrayList<>(), textures = new ArrayList<>();
        final List<ClientSelectionOwner.FailureStage> failures = new ArrayList<>();
        final List<Boolean> clears = new ArrayList<>();
        final List<SelectionStateSyncProto> reports = new ArrayList<>();
        List<String> layout = List.of("hat");
        boolean ready, sendFails;
        boolean metadata = true, switching = true, syncRoaming = true;
        Object installed;
        long generation = 1;
        long now;
        long instanceId = 1;
        final List<SelectionTarget> overflowWarnings = new ArrayList<>();
        int installs, revocations, forcedDefaults, readFailures;
        ModelId lastModel;
        Throwable installFailure;
        NamedRoamingSnapshot lastInitial;
        SelectionChangeProto selectionChangeWire;
        final Map<ModelId, String> directiveDenials = new HashMap<>();
        NamedRoamingSnapshot sample;
        Runnable join;

        Fixture(Path directory, boolean local) {
            this(directory, local, null);
        }

        Fixture(Path directory, boolean local, FullSelectionEntity entity) {
            this(directory, local, entity, RuntimeTrace.client()::context);
        }

        Fixture(Path directory, boolean local, FullSelectionEntity entity, Supplier<TraceContext> trace) {
            store = new PlayerPreferences(directory, work);
            this.local = local;
            activePlayer = entity == null ? this : entity;
            for (var target : List.of(A, B, C))
                members.put(target.modelId(), new Object());
            catalog = SelectionCatalogFixture.snapshot(SelectionCatalogFixture.record(A.modelId(), P),
                SelectionCatalogFixture.record(B.modelId(), Q),
                SelectionCatalogFixture.record(C.modelId(), OTHER_ROOT));
            owner = new ClientSelectionOwner(this, store, this, () -> now, trace);
        }

        public UUID account() {
            return playerAccount;
        }

        public Object authority() {
            return hostAuthority;
        }

        public boolean local() {
            return local;
        }

        public CatalogSnapshot localCatalog() {
            return catalog;
        }

        void publish(CatalogRecord... records) {
            catalog = SelectionCatalogFixture.snapshot(records);
            members.keySet().retainAll(catalog.byModelId().keySet());
            catalog.byModelId().keySet().forEach(id -> members.computeIfAbsent(id, ignored -> new Object()));
        }

        public ClientSelectionOwner.Player player() {
            return activePlayer;
        }

        @Override
        public long playerInstanceId() {
            return activePlayer == null ? 0 : instanceId;
        }

        void directive(SelectionTarget target, long observed) {
            owner.directive(target, instanceId, observed);
        }

        void forceDefault(long observed) {
            owner.forceDefault(activePlayer.entityId(), instanceId, observed);
        }

        public Object member(SelectionTarget target) {
            return target.modelId() == null ? INTRINSIC : members.get(target.modelId());
        }

        public String selectionDenial(SelectionTarget target) {
            return directiveDenials.get(target.modelId());
        }

        public List<String> fields(SelectionTarget target) {
            if ("deleted".equals(target.texture()))
                throw new IllegalArgumentException("Deleted texture");
            return metadata ? layout : null;
        }

        public boolean fullReady(SelectionTarget target) {
            return ready;
        }

        public boolean localContent(SelectionTarget target) {
            return local || localContainers.contains(target.modelId());
        }

        public PlayerPreferences.LocalSelection localFallback() {
            return new PlayerPreferences.LocalSelection(C.identity(), C.texture());
        }

        public void failure(SelectionTarget target, ClientSelectionOwner.FailureStage stage, Throwable failure) {
            failures.add(stage);
        }

        public String describeSelection(SelectionTarget target) {
            return "models/fixture";
        }

        @Override
        public void roamingOverflow(SelectionTarget target, int total, int synchronizedCount) {
            assertEquals(layout.size(), total);
            assertEquals(128, synchronizedCount);
            overflowWarnings.add(target);
        }

        public void readFailure(Throwable failure) {
            readFailures++;
        }

        public void writeFailure(Throwable failure) {
            fail(failure);
        }

        public void clearCompleted(boolean saved) {
            clears.add(saved);
        }

        public NegotiatedSessionPolicy businessPolicy() {
            return local ? null : new NegotiatedSessionPolicy(PlayerStateReportPolicy.gameServer(syncRoaming));
        }

        public boolean canSwitchModel() {
            return switching;
        }

        public boolean selection(int id, long playerInstanceId, SelectionTarget target, long intentId,
            RoamingDictionary dictionary, NamedRoamingSnapshot initial, boolean directiveResponse) {
            var current = owner.currentSelection();
            assertEquals(current.target(), target);
            assertEquals(current.intentId(), intentId);
            assertSame(current.operation(), owner.roaming().scope());
            sent.add(target);
            lastInitial = initial;
            selectionChangeWire = SelectionIntentProtocolTest.roundTripSelectionChange(id, playerInstanceId, target,
                intentId, initial, dictionary, directiveResponse);
            return !sendFails;
        }

        public boolean texture(int id, long intentId, String texture) {
            assertEquals(owner.currentSelection().intentId(), intentId);
            textures.add(new SelectionTarget(owner.currentSelection().target().modelId(), texture));
            return true;
        }

        public boolean report(SelectionStateSyncProto message) {
            assertNotNull(installed);
            reports.add(message);
            return true;
        }

        public void waitForAsyncUpdate() {
            var event = join;
            join = null;
            if (event != null)
                event.run();
        }

        public void selectModel(ModelId model, String texture, Object operation) {
            installs++;
            lastModel = model;
        }

        public boolean installedForSelection(Object operation) {
            return operation == installed;
        }

        public boolean matchesSelection(SelectionTarget target) {
            return target.equals(current().target());
        }

        public boolean resetRequested(long generation) {
            return this.generation == generation;
        }

        boolean reset() {
            return owner.confirmReset(this, current().operation(), generation);
        }

        public Throwable modelLoadFailure() {
            return installFailure;
        }

        public void revokeAssignment() {
            revocations++;
            installed = null;
        }

        public void forceWorldIntrinsic() {
            forcedDefaults++;
            installed = null;
        }

        public int entityId() {
            return 42;
        }

        public PlayerAnimatableCapability.RoamingSnapshot roamingSnapshot(PublishedModelId model) {
            return sample == null ? PlayerAnimatableCapability.RoamingSnapshot.unavailable(model)
                : new PlayerAnimatableCapability.RoamingSnapshot(model, sample.toPayload(layout), null, installed,
                    true);
        }

        void at(long time) {
            now = time;
            owner.tick();
        }

        ClientSelectionOwner.CurrentSelection current() {
            return owner.currentSelection();
        }

        void finishInstall() {
            installed = current().operation();
            owner.tick();
        }

        void commit(SelectionTarget target) throws Exception {
            ready = true;
            owner.select(target);
            settle();
            assertEquals(target, current().target());
        }

        void write(SelectionTarget target, NamedRoamingSnapshot snapshot) throws Exception {
            PreferenceTestDriver.await(store, store.writeRoaming(ACCOUNT, target.identity(), snapshot));
        }

        NamedRoamingSnapshot read(SelectionTarget target, String field) throws Exception {
            return PreferenceTestDriver.await(store, store.readRoaming(ACCOUNT, target.identity(), Set.of(field)))
                .rows().get(0);
        }

        void storageStep() throws Exception {
            PreferenceTestDriver.tick(store);
            work.awaitIdle();
        }

        void settle() throws Exception {
            for (int i = 0; i < 8; i++) {
                owner.tick();
                storageStep();
            }
            owner.tick();
        }

        public void close() {
            owner.close();
            store.writes().closeAndDrain();
            work.close();
        }
    }
}
