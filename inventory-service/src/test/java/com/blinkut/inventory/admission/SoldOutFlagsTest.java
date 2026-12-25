package com.blinkut.inventory.admission;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SoldOutFlagsTest {

    @Test
    @DisplayName("set, then cleared when stock comes back")
    void setAndClear() {
        SoldOutFlags flags = new SoldOutFlags(Duration.ofMinutes(1));
        flags.markSoldOut("s", "p", 1, flags.epoch("s", "p"));
        assertThat(flags.isSoldOut("s", "p", 1)).isTrue();
        assertThat(flags.isSoldOut("s", "q", 1)).isFalse();
        flags.clearAfterCommit("s", "p"); // no transaction: clears at once
        assertThat(flags.isSoldOut("s", "p", 1)).isFalse();
    }

    @Test
    @DisplayName("T1 reads epoch, T2 returns stock, T1 marks sold out → ignored (no false 409s)")
    void staleMarkIsIgnored() {
        SoldOutFlags flags = new SoldOutFlags(Duration.ofMinutes(1));
        long seen = flags.epoch("s", "p");   // T1: before its reserve
        flags.clearAfterCommit("s", "p");    // T2: a release commits
        flags.markSoldOut("s", "p", 1, seen);   // T1: its reserve found 0
        assertThat(flags.isSoldOut("s", "p", 1)).isFalse();
    }

    @Test
    @DisplayName("expires after max age even if nobody clears it")
    void expires() throws InterruptedException {
        SoldOutFlags flags = new SoldOutFlags(Duration.ofMillis(50));
        flags.markSoldOut("s", "p", 1, flags.epoch("s", "p"));
        Thread.sleep(80);
        assertThat(flags.isSoldOut("s", "p", 1)).isFalse();
    }

    @Test
    @DisplayName("O25: failing to get 5 refuses 5 or more, not 1; a later failure for 1 refuses everyone")
    void refusesOnlyTheQuantityThatFailedOrMore() {
        SoldOutFlags flags = new SoldOutFlags(Duration.ofMinutes(1));
        flags.markSoldOut("s", "p", 5, flags.epoch("s", "p"));
        assertThat(flags.isSoldOut("s", "p", 1)).isFalse();
        assertThat(flags.isSoldOut("s", "p", 4)).isFalse();
        assertThat(flags.isSoldOut("s", "p", 5)).isTrue();
        assertThat(flags.isSoldOut("s", "p", 6)).isTrue();

        flags.markSoldOut("s", "p", 1, flags.epoch("s", "p"));
        flags.markSoldOut("s", "p", 5, flags.epoch("s", "p")); // a slower request for 5 can't widen it again
        assertThat(flags.isSoldOut("s", "p", 1)).isTrue();
    }
}
