package com.elfmcys.ysm.client.demand;

import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.*;
import org.jetbrains.annotations.Nullable;

import com.elfmcys.ysm.client.entity.EntityModelDemand;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;

/** Owns active demand rules; resource owners and installation endpoints retain their own facts. */
public final class ClientDemandCoordinator implements AutoCloseable {
    public interface Resources extends ModelResourceDemand.Access {
        @Nullable
        ModelContent content(ModelId modelId);

        default @Nullable ModelContent content(PublishedModelId modelId) {
            return modelId instanceof PublishedModelId.Model model ? content(model.hash()) : null;
        }

        ResourceRequest resourceRequest(ModelId modelId, String target, String texture, ModelResourcePurpose purpose,
            Class<?> subject);

        ResourceRequest defaultResourceRequest(String target, ModelResourcePurpose purpose, Class<?> subject);

        void reportActiveModelUse(ResourceRequest request);

        void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable);

    }

    public record Assignment(@Nullable ResourceRequest request, @Nullable ResourceRequest fallback,
        ModelResourceDemand.Mode mode, boolean permitted, @Nullable Object operation) {
        public Assignment(@Nullable ResourceRequest request, @Nullable ResourceRequest fallback,
            ModelResourceDemand.Mode mode, boolean permitted) {
            this(request, fallback, mode, permitted, null);
        }
    }

    public enum InstallationResult {
        BUSY, INSTALLED, REJECTED, STALE
    }

    public interface Installation {
        Assignment assignment();

        boolean hasInstallation();

        boolean matches(ResourceRequest request, boolean full);

        @Nullable
        Throwable failure(ResourceRequest request);

        /** BUSY retains caller ownership; every other outcome consumes this independent lease. */
        InstallationResult install(ResourceRequest request, ResourceLease lease, boolean fallback, boolean full);

        default InstallationResult install(ResourceRequest request, ResourceLease lease, boolean fallback, boolean full,
            Object operation) {
            return install(request, lease, fallback, full);
        }
    }

    public interface CardDisplay {
        default void setInteractive(boolean interactive) {}

        void activate(ModelResourceDemand.Mode mode);

        void deactivate();

        boolean hasInstallation();
    }

    private final LongSupplier clock;
    private final Resources resources;
    private final BooleanSupplier eagerLoading;
    private PageScope readingPage;
    private final List<EntityModelDemand> entities = new ArrayList<>();
    private final Set<PageScope> pages = new HashSet<>();
    private Preparation hover;
    private PageScope hoverPage;
    private boolean closed;

    public ClientDemandCoordinator(LongSupplier clock, Resources resources, BooleanSupplier eagerLoading) {
        this.clock = Objects.requireNonNull(clock);
        this.resources = Objects.requireNonNull(resources);
        this.eagerLoading = Objects.requireNonNull(eagerLoading);
    }

    public EntityModelDemand register(Installation endpoint) {
        return register(endpoint, WorkPriority.BACKGROUND);
    }

    public EntityModelDemand register(Installation endpoint, WorkPriority priority) {
        if (closed)
            throw new IllegalStateException("Demand owner is closed");
        var scope = new EntityModelDemand(endpoint, priority, resources, clock, this::removeEntity);
        if (readingPage == null)
            entities.add(scope);
        else
            readingPage.afterFrame(() -> {
                if (!scope.isClosed() && !closed)
                    entities.add(scope);
            });
        return scope;
    }

    private void removeEntity(EntityModelDemand scope) {
        if (readingPage == null)
            entities.remove(scope);
        else
            readingPage.afterFrame(() -> entities.remove(scope));
    }

    public PageScope openPage(Object semanticIdentity) {
        if (closed)
            throw new IllegalStateException("Demand owner is closed");
        var page = new PageScope(Objects.requireNonNull(semanticIdentity), new ContinuousDemand<>());
        page.timeline.observe(semanticIdentity, clock.getAsLong());
        registerPage(page);
        return page;
    }

    public PageScope replacePage(@Nullable PageScope previous, Object semanticIdentity) {
        if (closed)
            throw new IllegalStateException("Demand owner is closed");
        if (previous != null && previous.matches(semanticIdentity))
            return previous;
        var timeline = previous == null || previous.ended ? new ContinuousDemand<Object>() : previous.timeline;
        timeline.observe(semanticIdentity, clock.getAsLong());
        var page = new PageScope(semanticIdentity, timeline);
        registerPage(page);
        if (previous != null)
            previous.close();
        return page;
    }

    private void registerPage(PageScope page) {
        if (readingPage == null)
            pages.add(page);
        else
            readingPage.afterFrame(() -> {
                if (!page.ended && !closed)
                    pages.add(page);
            });
    }

    public void tick() {
        if (closed || readingPage != null)
            return;
        var now = clock.getAsLong();
        for (var page : List.copyOf(pages))
            page.advance(now);
        if (hover != null)
            hover.advance(pageResourceMode(hoverPage.timeline, now));
        for (var scope : List.copyOf(entities))
            scope.advance(now);
    }

    private static ModelResourceDemand.Mode pageResourceMode(ContinuousDemand<?> timeline, long now) {
        if (timeline.pageEffectEligible(true, now, ContinuousDemand.NETWORK_SWITCH_DWELL_MILLIS))
            return ModelResourceDemand.Mode.ONLINE;
        if (timeline.pageEffectEligible(true, now, ContinuousDemand.LOCAL_SWITCH_DWELL_MILLIS))
            return ModelResourceDemand.Mode.OFFLINE;
        return ModelResourceDemand.Mode.READY;
    }

    private void closeUnused(@Nullable Preparation preparation) {
        if (preparation != null && preparation != hover)
            preparation.close();
    }

    private static Throwable cleanup(@Nullable Throwable failure, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure == null)
                return cleanupFailure;
            if (failure != cleanupFailure)
                failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    private static void throwCleanup(@Nullable Throwable failure) {
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }

    private void retireUses() {
        if (readingPage != null) {
            for (var page : pages)
                page.close();
            readingPage.afterFrame(this::retireUses);
            return;
        }
        Throwable failure = null;
        for (var page : List.copyOf(pages))
            failure = cleanup(failure, page::close);
        for (var scope : List.copyOf(entities))
            failure = cleanup(failure, scope::close);
        throwCleanup(failure);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            retireUses();
        }
    }

    public final class PageScope implements AutoCloseable {
        private final Object identity;
        private final ContinuousDemand<Object> timeline;
        private final ContinuousDemand<SelectionTarget> pointer = new ContinuousDemand<>();
        private final Map<CardDisplay, CardDemand> cards = new WeakHashMap<>();
        private final Set<EntityModelDemand> pageEntities = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<PageAction> actions = new ArrayList<>();
        private boolean ended;
        private boolean admitted;
        private boolean eager;
        private final Map<SelectionTarget, Preparation> automatic = new HashMap<>();
        private final List<Runnable> deferred = new ArrayList<>();

        private PageScope(Object identity, ContinuousDemand<Object> timeline) {
            this.identity = identity;
            this.timeline = timeline;
            eager = eagerLoading.getAsBoolean();
        }

        public boolean matches(Object nextIdentity) {
            return !ended && identity.equals(nextIdentity);
        }

        public boolean isClosed() {
            return ended;
        }

        public boolean eagerLoading() {
            return eager;
        }

        public ModelResourceDemand.Mode resourceMode() {
            requireOpen();
            return pageResourceMode(timeline, clock.getAsLong());
        }

        public void advance() {
            advance(clock.getAsLong());
        }

        /** Keeps page-owned inputs alive until every accepted task has returned to the frame owner. */
        public FrameUse beginFrame() {
            if (ended || readingPage != null)
                throw new IllegalStateException("Page cannot begin another frame");
            readingPage = this;
            return new FrameUse();
        }

        public final class FrameUse implements AutoCloseable {
            private boolean released;

            private FrameUse() {}

            @Override
            public void close() {
                if (released)
                    return;
                released = true;
                readingPage = null;
                Throwable failure = null;
                for (var cleanup : deferred)
                    failure = cleanup(failure, cleanup);
                deferred.clear();
                throwCleanup(failure);
            }
        }

        /** A frame can borrow another page's inputs while navigation is replacing it. */
        public void afterFrame(Runnable cleanup) {
            if (readingPage != null)
                readingPage.deferred.add(cleanup);
            else
                cleanup.run();
        }

        public void pointer(@Nullable SelectionTarget target) {
            if (ended)
                return;
            var now = clock.getAsLong();
            var previous = pointer.current();
            if (target == null) {
                pointer.end(now);
                admitted = false;
            } else if (pointer.observe(target, now)) {
                admitted = false;
            }
            if (readingPage == null) {
                publishCards(now);
            } else if (!Objects.equals(previous, target)) {
                afterFrame(() -> publishDeferredPointer(previous));
            }
        }

        private void publishDeferredPointer(@Nullable SelectionTarget previous) {
            if (ended)
                return;
            // A return to the same card during the frame still ends its previous audible interaction.
            if (previous != null) {
                for (var card : cards.entrySet()) {
                    if (previous.equals(card.getValue().target()))
                        card.getKey().setInteractive(false);
                }
            }
            publishCards(clock.getAsLong());
        }

        public void card(CardDisplay display, SelectionTarget target, boolean automaticPreparation) {
            requireOpen();
            cards.put(display, new CardDemand(target, automaticPreparation));
        }

        public void entity(EntityModelDemand scope) {
            requireOpen();
            pageEntities.removeIf(EntityModelDemand::isClosed);
            scope.bindPage(this::isClosed);
            pageEntities.add(scope);
        }

        public boolean preparing(SelectionTarget target) {
            if (ended)
                return false;
            var preparation = preparation(target);
            return preparation != null && preparation.failure() == null && (preparation.acquisition == null
                || preparation.anchor != null || preparation.acquisition.hasUnfinishedWork());
        }

        private Preparation preparation(SelectionTarget target) {
            return hoverPage == this && hover.target.equals(target) ? hover : automatic.get(target);
        }

        public @Nullable Throwable preparationFailure(SelectionTarget target) {
            var preparation = preparation(target);
            return preparation == null ? null : preparation.failure();
        }

        private void requireOpen() {
            if (ended)
                throw new IllegalStateException("Page is closed");
        }

        public void removeCard(CardDisplay display) {
            afterFrame(() -> cards.remove(display));
        }

        public void action(PageAction action) {
            requireOpen();
            actions.add(action);
        }

        private void advance(long now) {
            if (ended)
                return;
            var nextEager = eagerLoading.getAsBoolean();
            if (eager != nextEager) {
                eager = nextEager;
                for (var action : actions)
                    action.eagerChanged(eager);
            }
            if (readingPage != null)
                return;
            var mode = pageResourceMode(timeline, now);
            if (!admitted && mode != ModelResourceDemand.Mode.READY
                && pointer.elapsedAtLeast(now, ContinuousDemand.HOVER_DWELL_MILLIS)) {
                admitted = true;
                var previous = hover;
                var target = pointer.current();
                if (hoverPage != this || !previous.target.equals(target)) {
                    hover = automatic.remove(target);
                    if (hover == null)
                        hover = new Preparation(target);
                }
                hoverPage = this;
                closeUnused(previous);
            }
            publishCards(now);
            if (eager && mode != ModelResourceDemand.Mode.READY) {
                for (var card : cards.entrySet()) {
                    var demand = card.getValue();
                    var target = demand.target();
                    if (demand.automaticPreparation() && !card.getKey().hasInstallation()
                        && !(hoverPage == this && hover.target.equals(target)))
                        automatic.computeIfAbsent(target, Preparation::new).wanted = true;
                }
            }
            // An installed card already owns an independent lease. A detached card's
            // accepted probe can finish without holding its target past completion.
            for (var it = automatic.values().iterator(); it.hasNext();) {
                var preparation = it.next();
                if (preparation.wanted) {
                    preparation.wanted = false;
                    preparation.advance(ModelResourceDemand.Mode.OFFLINE);
                } else if (!preparation.finishOfflineProbe()) {
                    it.remove();
                    preparation.close();
                }
            }
            actions.forEach(action -> action.advance(mode));
        }

        private void publishCards(long now) {
            for (var card : cards.entrySet()) {
                var interactive = pointer.isCurrent(card.getValue().target());
                card.getKey().setInteractive(interactive);
                if (!eager && !(interactive && pointer.elapsedAtLeast(now, ContinuousDemand.HOVER_DWELL_MILLIS))) {
                    card.getKey().deactivate();
                } else {
                    card.getKey().activate(ModelResourceDemand.Mode.READY);
                }
            }
        }

        @Override
        public void close() {
            if (ended)
                return;
            ended = true;
            afterFrame(this::finishClose);
        }

        private void finishClose() {
            pages.remove(this);
            Throwable failure = null;
            if (hoverPage == this) {
                var previous = hover;
                hover = null;
                hoverPage = null;
                failure = cleanup(failure, previous::close);
            }
            for (var preparation : automatic.values())
                failure = cleanup(failure, preparation::close);
            automatic.clear();
            var previousCards = List.copyOf(cards.keySet());
            cards.clear();
            for (var card : previousCards)
                failure = cleanup(failure, card::deactivate);
            var previousEntities = List.copyOf(pageEntities);
            pageEntities.clear();
            for (var scope : previousEntities)
                failure = cleanup(failure, scope::close);
            var previousActions = List.copyOf(actions);
            actions.clear();
            for (var action : previousActions)
                failure = cleanup(failure, action::close);
            pointer.reset();
            throwCleanup(failure);
        }
    }

    private record CardDemand(SelectionTarget target, boolean automaticPreparation) {
    }

    public interface PageAction extends AutoCloseable {
        void advance(ModelResourceDemand.Mode allowed);

        default void eagerChanged(boolean eager) {}

        @Override
        void close();
    }

    private final class Preparation implements AutoCloseable {
        private final SelectionTarget target;
        private ModelResourceDemand acquisition;
        private ResourceLease anchor;
        private ModelContent content;
        private boolean wanted;
        private Throwable failure;

        private Preparation(SelectionTarget target) {
            this.target = target;
        }

        private void advance(ModelResourceDemand.Mode mode) {
            if (failure != null)
                return;
            try {
                var request = target.modelId() == null
                    ? resources.defaultResourceRequest("player", ModelResourcePurpose.GUI, null) : resources
                        .resourceRequest(target.modelId(), "player", target.texture(), ModelResourcePurpose.GUI, null);
                var nextContent = resources.content(request.modelId());
                if (acquisition == null || !acquisition.request().equals(request) || nextContent != content) {
                    var previous = acquisition;
                    var previousAnchor = anchor;
                    acquisition = new ModelResourceDemand(resources, request);
                    content = nextContent;
                    anchor = null;
                    try {
                        anchor = acquisition.advance(mode);
                    } finally {
                        var cleanupFailure = previous == null ? null : cleanup(null, previous::close);
                        if (previousAnchor != null)
                            cleanupFailure = cleanup(cleanupFailure, previousAnchor::close);
                        throwCleanup(cleanupFailure);
                    }
                } else {
                    if (anchor != null && !anchor.isCurrent(request)) {
                        anchor.close();
                        anchor = null;
                    }
                    if (anchor == null)
                        anchor = acquisition.advance(mode);
                }
            } catch (RuntimeException error) {
                failure = error;
            }
        }

        private boolean finishOfflineProbe() {
            if (acquisition == null || !acquisition.hasUnfinishedWork())
                return false;
            anchor = acquisition.advance(ModelResourceDemand.Mode.OFFLINE);
            return acquisition.hasUnfinishedWork();
        }

        private @Nullable Throwable failure() {
            if (failure != null || acquisition == null)
                return failure;
            return acquisition.denied() ? new IllegalStateException("Current content policy denies new model use")
                : acquisition.failure();
        }

        @Override
        public void close() {
            var failure = acquisition == null ? null : cleanup(null, acquisition::close);
            if (anchor != null) {
                var owned = anchor;
                anchor = null;
                failure = cleanup(failure, owned::close);
            }
            throwCleanup(failure);
        }
    }
}
