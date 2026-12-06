package com.elfmcys.ysm.diagnostics;

import java.util.Locale;
import org.jetbrains.annotations.Nullable;

/** Borrows an explicitly supplied request across synchronous file and database calls. */
public final class StorageTrace {
    private static final ThreadLocal<Origin> ACTIVE = new ThreadLocal<>();
    private static final TraceCategory CATEGORY = TraceCategory.STORAGE;

    public enum Event {
        FILE_OPEN("f-open"), FILE_OPEN_FAILED("f-open-fail"), FILE_CLOSE("f-close"), FILE_CLOSE_FAILED("f-close-fail"),
        DB_FOUND("db-found"), DB_MISSING("db-missing"), DB_REJECTED("db-reject"), DB_FAILED("db-fail"),
        DB_CANCELLED("db-cancel"), DB_DELIVERY("db-delivery"), DB_COMMIT("db-commit"), DB_ROLLBACK("db-rollback"),
        DB_UNKNOWN("db-unknown"), FILE_READ("f-read"), FILE_READ_FAILED("f-read-fail");

        final String label = name().toLowerCase(Locale.ROOT);
        final TraceCounter column;

        Event(String key) {
            column = TraceCounter.info(CATEGORY, ordinal(), key);
        }
    }

    public record Origin(TraceContext context, boolean batch) {
        public boolean enabled() {
            return context.enabled(CATEGORY);
        }

        public void report(Event event, String operation, Object target) {
            report(event, null, operation, target, null);
        }

        public void reportDatabase(Event event, String database, String operation, String path,
            @Nullable Object reason) {
            report(event, database, operation, path, reason);
        }

        private void report(Event event, @Nullable String database, String operation, Object target,
            @Nullable Object reason) {
            if (!enabled())
                return;
            if (batch) {
                context.count(event.column, 1, () -> {
                    var label = String.valueOf(target);
                    var sample = new StringBuilder(128);
                    if (database != null)
                        sample.append("db=").append(database).append(' ');
                    sample.append(operation);
                    if (reason != null)
                        sample.append(" reason=").append(reason);
                    sample.append(' ').append(label, 0, Math.min(label.length(), Math.max(0, 128 - sample.length())));
                    return sample.toString();
                });
            } else {
                context.info(CATEGORY, event.label + ' ' + (database == null ? "" : "database=" + database + ' ')
                    + "operation=" + operation + " target=" + target + (reason == null ? "" : " reason=" + reason));
            }
        }

        public void direct(String body) {
            context.info(CATEGORY, body);
        }
    }

    @FunctionalInterface
    public interface Binding extends AutoCloseable {
        @Override
        void close();
    }

    private static final Binding UNCHANGED = () -> {
    };

    private StorageTrace() {}

    public static @Nullable Origin capture() {
        return ACTIVE.get();
    }

    public static @Nullable TraceContext current() {
        var origin = capture();
        return origin == null ? null : origin.context();
    }

    public static Binding use(@Nullable TraceContext trace) {
        return bind(trace == null ? null : new Origin(trace, false));
    }

    public static Binding batch(@Nullable TraceContext trace) {
        return bind(trace == null ? null : new Origin(trace, true));
    }

    public static Binding bind(@Nullable Origin origin) {
        var previous = capture();
        if (previous == origin)
            return UNCHANGED;
        set(origin);
        return () -> set(previous);
    }

    private static void set(@Nullable Origin origin) {
        if (origin == null)
            ACTIVE.remove();
        else
            ACTIVE.set(origin);
    }

    public static void report(@Nullable Origin origin, Event event, String operation, Object target) {
        if (origin != null)
            origin.report(event, operation, target);
    }
}
