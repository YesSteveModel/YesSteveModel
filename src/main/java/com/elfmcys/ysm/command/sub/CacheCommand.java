package com.elfmcys.ysm.command.sub;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.model.domain.PublicFailure;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.util.ArrayDeque;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/** Command syntax and committed per-root feedback shared by the two host dispatchers. */
public final class CacheCommand {
    private CacheCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        return tree("ysm", (source, all) -> {
            try (var ignored = StorageTrace.use(ServerModelService.traceFor(source.getServer()).context())) {
                return ServerModelService.instance().cacheCommands().schedule(all, () -> true,
                    message -> source.sendSuccess(() -> message, false), source::sendFailure);
            } catch (RuntimeException failure) {
                source.sendFailure(
                    Component.translatable("commands.ysm.cache.failure", "cache", PublicFailure.summary(failure)));
                return 0;
            }
        }).requires(source -> source.hasPermission(2));
    }

    public static LiteralArgumentBuilder<CommandSourceStack> tree(String root,
        BiFunction<CommandSourceStack, Boolean, Integer> action) {
        return Commands.literal("cache").executes(context -> {
            context.getSource().sendSystemMessage(Component.translatable("commands.ysm.cache.help", root));
            return Command.SINGLE_SUCCESS;
        }).then(Commands.literal("prune-next").executes(context -> action.apply(context.getSource(), false))
            .then(Commands.literal("all").executes(context -> action.apply(context.getSource(), true))));
    }

    /**
     * Execution: the owning host submits, consumes and closes on its own thread. Messages follow durable outcomes.
     *
     * <p>
     * Ownership: retirement releases observations; admitted persistence still belongs to storage.
     *
     * <p>
     * Seam: reports [maintenance results](docs/architecture/model-management/storage/overview.md#共享存储与清理).
     */
    public static final class Feedback implements AutoCloseable {
        private final ModelStorageInfra storage;
        private final ArrayDeque<Pending> pending = new ArrayDeque<>();

        public Feedback(ModelStorageInfra storage) {
            this.storage = storage;
        }

        public int schedule(boolean all, BooleanSupplier current, Consumer<Component> success,
            Consumer<Component> failure) {
            pending.addLast(new Pending(storage.pruneNext(all), all, current, success, failure));
            return Command.SINGLE_SUCCESS;
        }

        public void tick() {
            for (int remaining = pending.size(); remaining > 0; remaining--) {
                var command = pending.removeFirst();
                if (!command.current().getAsBoolean()) {
                    command.reset().close();
                    continue;
                }
                var results = command.reset().poll();
                if (results == null) {
                    pending.addLast(command);
                    continue;
                }
                command.reset().close();
                report(command, results);
            }
        }

        @Override
        public void close() {
            for (var command : pending)
                command.reset().close();
            pending.clear();
        }

        private void report(Pending command, List<ModelStorageInfra.PruneReset> results) {
            for (var result : results) {
                var region = Component.translatable(
                    result.local() ? result.global() ? "commands.ysm.cache.local_global" : "commands.ysm.cache.local"
                        : "commands.ysm.cache.global");
                if (result.succeeded()) {
                    command.success().accept(Component.translatable(command.all() && result.global()
                        ? "commands.ysm.cache.scheduled_all" : "commands.ysm.cache.scheduled", region));
                } else {
                    var reason = result.failure() == null ? String.valueOf(result.storage())
                        : PublicFailure.summary(result.failure());
                    com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Cache prune-next reset failed: {} {}", result.root(),
                        reason, result.failure());
                    command.failure().accept(Component.translatable("commands.ysm.cache.failure", region, reason));
                }
            }
            if (!storage.paths().globalEnabled())
                command.success().accept(Component.translatable("commands.ysm.cache.global_disabled"));
        }

        private record Pending(ModelStorageInfra.PruneResetLease reset, boolean all, BooleanSupplier current,
            Consumer<Component> success, Consumer<Component> failure) {
        }
    }
}
