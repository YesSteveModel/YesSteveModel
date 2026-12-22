package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.client.entity.EntityModelBindingTest.FakeLease;
import com.elfmcys.ysm.client.entity.EntityModelBindingTest.FakeModelAccess;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Two consumers share the fixture's real target and program. The fixture holds the physical leases. */
public final class EffectPresentationChecks {
    private EffectPresentationChecks() {}

    private static void install(FakeModelAccess models, EntityModelBinding binding, ModelRenderTarget target,
        String texture) {
        var model = target.modelHash();
        binding.select(model, "player", texture, new Object());
        var request = models.resourceRequest(model, "player", texture);
        var current = binding.session();
        assertEquals(InstallationResult.INSTALLED,
            DemandFixtures.accept(binding, request, FakeLease.ready(model, target), false, true,
                (next, fallback) -> current == null ? DemandFixtures.candidate(next, fallback)
                    : new EntityModelBinding.Candidate(current, EntityModelBinding.Publication::publish)));
    }

    private static Source view(EntityModelBinding binding) {
        return new Source(binding.resourceHolder().model.effectResources(), 1, 0, 0, 0, false,
            binding.presentation(EffectSettings.OTHER), EffectSettings.defaults(true));
    }

    private static RemotePublicationSnapshot publication(ModelRenderTarget target, boolean allowed) {
        var entry = new PublicationEntry(target.stateIdentity().content(), new HierarchyPath("local:test"),
            CatalogAccess.AUTHORIZED, allowed);
        return new RemotePublicationSnapshot(List.of(entry), Set.of(), List.of(), Map.of());
    }

    public static void verify(ModelRenderTarget main, ModelRenderTarget alternate) {
        var models = new FakeModelAccess();
        var connection = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        models.worldSession = connection;
        connection.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
        connection.commitAcceptedSession();
        connection.publishFull(publication(main, true));
        try (var first = new DemandFixtures.Owner(models); var second = new DemandFixtures.Owner(models)) {
            var a = first.binding();
            var b = second.binding();
            install(models, a, main, "main");
            install(models, b, main, "main");
            var original = view(a);
            a.syncWorldUse(true);
            b.syncWorldUse(true);
            var sibling = view(b);
            assertSame(original.resources().parameters().plan().entries().get(0).passes().get(0),
                sibling.resources().parameters().plan().entries().get(0).passes().get(0));
            assertSame(original.presentation(), view(a).presentation());
            assertNotSame(original.presentation(), sibling.presentation());
            a.revokePresentation();
            var unblocked = view(a);
            assertFalse(original.presentation().valid());
            assertTrue(unblocked.presentation().valid());
            assertTrue(sibling.presentation().valid());

            var animation = a.session();
            install(models, a, alternate, "blue");
            assertSame(animation, a.session());
            var rebound = view(a);
            assertFalse(unblocked.presentation().valid());
            assertTrue(rebound.presentation().valid());
            a.syncWorldUse(true);
            DemandFixtures.release(a);
            assertFalse(rebound.presentation().valid());
            assertSame(sibling.presentation(), view(b).presentation());
            assertTrue(sibling.presentation().valid());

            install(models, a, main, "main");
            var pending = view(a);
            a.syncWorldUse(true);
            assertTrue(pending.presentation().valid());
            connection.publishPublication(publication(main, false));
            assertFalse(pending.presentation().valid());
            assertFalse(sibling.presentation().valid());
            DemandFixtures.release(a);
            install(models, a, main, "main");
            var late = view(a);
            a.syncWorldUse(true);
            assertFalse(late.presentation().valid());
            connection.publishPublication(publication(main, true));
            assertFalse(late.presentation().valid());
            assertFalse(sibling.presentation().valid());
            assertFalse(pending.presentation().valid());

            DemandFixtures.release(a);
            install(models, a, main, "main");
            a.syncWorldUse(true);
            var fresh = view(a);
            assertTrue(fresh.presentation().valid());
            connection.close();
            assertFalse(fresh.presentation().valid());
        } finally {
            connection.close();
        }
    }
}
