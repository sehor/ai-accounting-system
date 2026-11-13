package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class BalanceReadMetadataTest {
    @AfterEach void clear() { BalanceReadMetadata.clear(); }

    @Test void fallbackCannotBeHiddenByALaterProjectionRead() {
        var old = OffsetDateTime.parse("2026-11-01T00:00:00Z");
        BalanceReadMetadata.set("live-fallback", old, 900);
        BalanceReadMetadata.set("projection", old.plusHours(1), 10);
        assertThat(BalanceReadMetadata.current())
                .isEqualTo(new BalanceReadMetadata.Metadata("live-fallback", old, 900));
    }

    @Test void aggregationIsIndependentOfReadOrderAndClearStartsAnotherRequest() {
        var old = OffsetDateTime.parse("2026-11-01T00:00:00Z");
        BalanceReadMetadata.set("projection", old.plusHours(1), -1);
        BalanceReadMetadata.set("live-fallback", old, 900);
        assertThat(BalanceReadMetadata.current())
                .isEqualTo(new BalanceReadMetadata.Metadata("live-fallback", old, 900));
        BalanceReadMetadata.clear();
        assertThat(BalanceReadMetadata.current()).isNull();
        BalanceReadMetadata.set("projection", old.plusHours(2), -10);
        assertThat(BalanceReadMetadata.current().source()).isEqualTo("projection");
        assertThat(BalanceReadMetadata.current().lagMs()).isZero();
    }

    @Test void severalProjectionReadsReportTheOldestWatermarkAndLargestLag() {
        var old = OffsetDateTime.parse("2026-11-01T00:00:00Z");
        BalanceReadMetadata.set("projection", old, 20);
        BalanceReadMetadata.set("projection", old.plusHours(1), 30);
        assertThat(BalanceReadMetadata.current())
                .isEqualTo(new BalanceReadMetadata.Metadata("projection", old, 30));
    }
}
