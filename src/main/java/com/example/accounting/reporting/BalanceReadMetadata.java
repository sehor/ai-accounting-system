package com.example.accounting.reporting;

import java.time.OffsetDateTime;

/** Request-local metadata used to expose whether a report came from the projection or live facts. */
public final class BalanceReadMetadata {

    private static final ThreadLocal<Metadata> CURRENT = new ThreadLocal<>();

    private BalanceReadMetadata() {
    }

    public static void set(String source, OffsetDateTime asOf, long lagMs) {
        Metadata previous = CURRENT.get();
        if (previous == null) {
            CURRENT.set(new Metadata(source, asOf, Math.max(0, lagMs)));
            return;
        }
        // A response may read several periods/sources. Never let a later READY
        // period conceal a live fallback, an older watermark, or a larger lag.
        String combinedSource = "live-fallback".equals(previous.source()) || "live-fallback".equals(source)
                ? "live-fallback" : source;
        OffsetDateTime oldest = previous.asOf().isBefore(asOf) ? previous.asOf() : asOf;
        CURRENT.set(new Metadata(combinedSource, oldest, Math.max(previous.lagMs(), Math.max(0, lagMs))));
    }

    public static Metadata current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }

    public record Metadata(String source, OffsetDateTime asOf, long lagMs) {
    }
}
