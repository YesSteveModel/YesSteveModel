package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.expression.aot.ExpressionWarning;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.util.StringPool;
import com.google.gson.GsonBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.Util;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;

/** Exercises the catalog frame after real model publication in the Forge client. */
public final class TwoCardIsolationHostProbe {
    private static final List<String> MODELS = List.of("source-control", "source-collision");
    private static final List<Map<String, Object>> RESULTS = new ArrayList<>();
    private static Scenario scenario;

    private TwoCardIsolationHostProbe() {}

    public static boolean tick(Path output) throws Exception {
        var service = ClientModelService.instance();
        if (scenario == null) {
            var name = MODELS.get(RESULTS.size());
            var entry = service.catalog().models().values().stream()
                .filter(model -> model.displayPath().equals("global:" + name)).findFirst().orElse(null);
            if (entry == null)
                return false;
            scenario = new Scenario(service, entry, name, RESULTS.size() != 0);
        }
        try {
            var result = scenario.tick();
            if (result == null)
                return false;
            RESULTS.add(result);
        } catch (RuntimeException | Error failure) {
            scenario.close();
            throw failure;
        }
        scenario.close();
        scenario = null;
        Files.writeString(output.resolve("two-card-isolation.json"),
            new GsonBuilder().setPrettyPrinting().create().toJson(RESULTS));
        return RESULTS.size() == MODELS.size();
    }

    private static final class Scenario implements AutoCloseable {
        private final String name;
        private final String firstBone;
        private final ClientDemandCoordinator.PageScope page;
        private final CatalogPageFrame frame;
        private final CustomGuiPlayerEntity first = new CustomGuiPlayerEntity();
        private final CustomGuiPlayerEntity second = new CustomGuiPlayerEntity();
        private final ObservedCard firstCard;
        private final ObservedCard secondCard;
        private List<Float> initialPositions;
        private Set<String> sources;
        private float lastHealthyPosition;

        Scenario(ClientModelService service, ClientCatalogEntry entry, String name, boolean collision) {
            this.name = name;
            firstBone = collision ? "nest/bone/root" : "nest/root";
            page = java.util.Objects.requireNonNull(service.demands(), "Client session").openPage(this);
            frame = new CatalogPageFrame(page, service::createAssetBatch);
            page.action(frame);
            // Use the same target with an idle program and an authored preview to isolate their frame outputs.
            var idle =
                new CatalogModelCardState(frame, page, entry, new SelectionTarget(entry.modelHash(), ""), first, false);
            firstCard = new ObservedCard(new CatalogPageFrame.Card() {
                @Override
                public SelectionTarget target() {
                    return idle.target();
                }

                @Override
                public boolean containsPointer(double x, double y) {
                    return false;
                }

                @Override
                public CatalogModelCardState prepareFrame(float partialTick, int mouseX, int mouseY, long now) {
                    idle.captureInput(partialTick, false, false, now, false);
                    return idle;
                }
            });
            secondCard = new ObservedCard(
                new CatalogModelButton(60, 0, entry, () -> false, frame, page, second, (model, defaultTexture) -> {
                }, target -> {
                }, () -> false));
            page.pointer(firstCard.target());
        }

        Map<String, Object> tick() {
            if (initialPositions == null) {
                prepare();
                if (firstCard.state.prepared() == null || secondCard.state.prepared() == null)
                    return null;
                require(first.getModelRenderTarget() == second.getModelRenderTarget(), "cards must share one target");
                float firstValue = position(first, firstBone);
                float secondValue = position(second, "root");
                require(firstValue == 11 && secondValue == 22,
                    name + " initial positions " + firstValue + ", " + secondValue);
                initialPositions = List.of(firstValue, secondValue);
                lastHealthyPosition = secondValue;
                var warnings = first.getModelRenderTarget().animationStore().statementWarnings();
                sources = warnings.stream().map(ExpressionWarning::sourceLocation).collect(Collectors.toSet());
                require(
                    warnings.stream().map(ExpressionWarning::programKey).distinct().count() == 2 && sources.equals(
                        Set.of("player/animation/main/idle/bone/" + firstBone.replace("/", "%2F") + "/position/0/pre/0",
                            "player/animation/main/idle%2Fbone%2Fnest/bone/root/position/0/pre/0")),
                    name + " sampled the wrong structural sources " + warnings);
                return null;
            }

            // A cached pose would retain the previous value, regardless of when the instruction becomes due.
            boolean onGround = lastHealthyPosition == 22;
            second.getEntity().setOnGround(onGround);
            var failure = new ArrayList<ExecutionFailure>();
            var logger = (Logger)YesSteveModel.LOGGER;
            var previous = logger.getLevel();
            var capture = new AbstractAppender("two-card-isolation", null, null, false) {
                @Override
                public void append(LogEvent event) {
                    if (event.getThrown() instanceof ExecutionFailure execution)
                        failure.add(execution);
                }
            };
            capture.start();
            logger.setLevel(Level.DEBUG);
            logger.addAppender(capture);
            try {
                prepare();
            } finally {
                logger.removeAppender(capture);
                logger.setLevel(previous);
                capture.stop();
            }
            if (failure.isEmpty()) {
                require(firstCard.state.prepared() != null,
                    name + " first card lost its pose without provider failure");
                lastHealthyPosition = position(second, "root");
                return null;
            }
            require(firstCard.state.prepared() == null, name + " failing card published a pose");
            require(failure.size() == 1, name + " expected one failed GUI update, got " + failure);
            var execution = failure.get(0);
            var cause = execution.getCause();
            require(
                cause instanceof IllegalArgumentException
                    && "particle accepts at most 254 values".equals(cause.getMessage()),
                name + " wrong provider cause " + cause);
            var provenance = execution.provenance();
            require("player".equals(provenance.targetId()), name + " wrong failure target " + provenance.targetId());
            require("main/animation/main/idle/instruction/0/0".equals(provenance.programLocation()),
                name + " wrong failure program location " + provenance.programLocation());
            var pose = secondCard.state.prepared();
            require(pose != null && second.consumePrepared(pose, ignored -> true),
                name + " healthy card did not publish a consumable pose");
            float healthyValue = position(second, "root");
            require(healthyValue == (onGround ? 23 : 22) && healthyValue != lastHealthyPosition,
                name + " healthy position after sibling failure " + healthyValue + ", previous " + lastHealthyPosition);
            require(!first.hasPendingUpdate() && !second.hasPendingUpdate(), name + " frame left an owner reserved");
            var failedSource = provenance.targetId() + "/" + provenance.programLocation();
            return Map.of("model", name, "initialPositions", initialPositions, "sampledSources",
                sources.stream().sorted().toList(), "failedSource", failedSource, "providerFailure", cause.toString(),
                "previousHealthyPosition", lastHealthyPosition, "healthyPosition", healthyValue);
        }

        private void prepare() {
            frame.prepare(List.of(firstCard, secondCard), List.of(), 0.5F, -1, -1, Util.getMillis());
        }

        @Override
        public void close() {
            page.close();
        }
    }

    private static float position(CustomGuiPlayerEntity entity, String bone) {
        var view = entity.getBone(StringPool.computeIfAbsent(bone));
        require(view != null, "Missing authored bone " + bone);
        return view.getPositionX();
    }

    private static void require(boolean condition, String message) {
        if (!condition)
            throw new AssertionError(message);
    }

    private static final class ObservedCard implements CatalogPageFrame.Card {
        private final CatalogPageFrame.Card card;
        private CatalogModelCardState state;

        ObservedCard(CatalogPageFrame.Card card) {
            this.card = card;
        }

        @Override
        public SelectionTarget target() {
            return card.target();
        }

        @Override
        public boolean containsPointer(double x, double y) {
            return card.containsPointer(x, y);
        }

        @Override
        public CatalogModelCardState prepareFrame(float partialTick, int mouseX, int mouseY, long now) {
            state = card.prepareFrame(partialTick, mouseX, mouseY, now);
            return state;
        }
    }
}
