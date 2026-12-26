/*
 * Copyright 2021-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dk.trustworks.essentials.examples.trading._demo_harness.load_driver;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Design §4's steady-state check when no bucket lies outside the bursts (a trading-session run): every burst must have
 * recovered within 30 s, except one the fault window hit, which the fault's own recovery check judges - and a burst is
 * judged only by the booked buckets inside its own session.
 */
class LoadDriverSteadyStateTest {
    private static final Instant T0   = Instant.parse("2026-12-16T10:00:00Z");
    private static final double  FAST = 2_000;
    private static final double  SLOW = 15_000;

    /** Four 6 s bursts, 60 s apart: each one's exclusion (10 s before its open to 30 s after its end) leaves gaps. */
    private static final List<LoadDriver.Burst> BURSTS = List.of(burst(0), burst(60), burst(120), burst(180));

    private static LoadDriver.Burst burst(int openSecond) {
        return new LoadDriver.Burst(at(openSecond), at(openSecond + 6));
    }

    private static Instant at(int second) {
        return T0.plusSeconds(second);
    }

    private static List<Map.Entry<Instant, Double>> buckets(Object... secondAndP99) {
        var buckets = new ArrayList<Map.Entry<Instant, Double>>();
        for (int i = 0; i < secondAndP99.length; i += 2) {
            buckets.add(Map.entry(at((Integer) secondAndP99[i]), (Double) secondAndP99[i + 1]));
        }
        return buckets;
    }

    @Test
    void a_burst_overlapping_the_fault_window_is_left_to_the_fault_check() {
        // Burst 2 (open at 60 s) is where the instance was killed: slow until 120 s, 54 s after its end
        var buckets = buckets(0, FAST, 10, FAST,
                              60, SLOW, 70, SLOW, 80, SLOW, 90, SLOW,
                              120, FAST, 130, FAST,
                              180, FAST, 190, FAST);

        var result = LoadDriver.steadyState(buckets, BURSTS, at(60), at(65));

        assertThat(result.get("bucketsChecked")).isEqualTo(0);
        assertThat(result.get("judgedBy")).isEqualTo("burst recovery (no bucket outside the bursts)");
        assertThat(result.get("recoverySeconds")).isEqualTo(List.of(4L, 54L, 4L, 4L));
        assertThat(result.get("excludedBursts")).isEqualTo(List.of(at(60) + " (fault window)"));
        assertThat(result.get("passed")).isEqualTo(true);
    }

    @Test
    void a_slow_burst_outside_the_fault_window_still_fails() {
        // As above, and burst 3 (open at 120 s, outside the fault window and its 30 s) is slow until 180 s too
        var buckets = buckets(0, FAST, 10, FAST,
                              60, SLOW, 70, SLOW, 80, SLOW, 90, SLOW,
                              120, SLOW, 130, SLOW,
                              180, FAST, 190, FAST);

        var result = LoadDriver.steadyState(buckets, BURSTS, at(60), at(65));

        assertThat(result.get("recoverySeconds")).isEqualTo(List.of(4L, 114L, 54L, 4L));
        assertThat(result.get("excludedBursts")).isEqualTo(List.of(at(60) + " (fault window)"));
        assertThat(result.get("passed")).isEqualTo(false);
    }

    @Test
    void without_a_fault_every_burst_is_judged() {
        var buckets = buckets(0, FAST, 10, FAST,
                              60, SLOW, 70, SLOW, 80, SLOW, 90, SLOW,
                              120, FAST, 130, FAST,
                              180, FAST, 190, FAST);

        var result = LoadDriver.steadyState(buckets, BURSTS, null, null);

        assertThat((List<?>) result.get("excludedBursts")).isEmpty();
        assertThat(result.get("passed")).isEqualTo(false);
    }

    @Test
    void with_every_burst_in_the_fault_window_nothing_is_judged_and_the_check_fails() {
        var buckets = buckets(0, FAST, 10, FAST, 60, FAST, 70, FAST, 120, FAST, 130, FAST, 180, FAST, 190, FAST);

        // Opened at the first burst and never closed
        var result = LoadDriver.steadyState(buckets, BURSTS, at(0), null);

        assertThat((List<?>) result.get("excludedBursts")).hasSize(4);
        assertThat(result.get("judgedBy")).isEqualTo("nothing (no bucket outside the bursts, every burst in the fault window)");
        assertThat(result.get("passed")).isEqualTo(false);
    }

    @Test
    void a_burst_whose_session_closed_with_nothing_booked_after_it_recovered_by_the_session_close() {
        // The session closed 8 s after the burst's end, before any order placed after it was booked; the next booked
        // bucket lies in the next session, a weekend later - it must not decide this burst's recovery
        var burst   = new LoadDriver.Burst(at(0), at(6), at(14));
        var buckets = buckets(0, SLOW, 250, FAST);

        var recovery = LoadDriver.burstRecovery(burst, buckets);

        assertThat(recovery.seconds()).isNull();
        assertThat(recovery.recovered()).isTrue();
        assertThat(recovery.bySessionClose()).isTrue();
    }

    @Test
    void a_burst_still_slow_when_its_session_closed_did_not_recover() {
        var burst   = new LoadDriver.Burst(at(0), at(6), at(24));
        var buckets = buckets(0, SLOW, 10, SLOW, 20, SLOW, 250, FAST);

        var recovery = LoadDriver.burstRecovery(burst, buckets);

        assertThat(recovery.seconds()).isNull();
        assertThat(recovery.recovered()).isFalse();
        assertThat(recovery.bySessionClose()).isFalse();
    }

    @Test
    void a_burst_is_judged_by_the_first_fast_bucket_inside_its_session() {
        var burst = new LoadDriver.Burst(at(0), at(6), at(60));

        assertThat(LoadDriver.burstRecovery(burst, buckets(0, SLOW, 10, SLOW, 20, FAST)))
                .isEqualTo(new LoadDriver.BurstRecovery(14L, true, false));
        assertThat(LoadDriver.burstRecovery(burst, buckets(0, SLOW, 10, SLOW, 20, SLOW, 30, SLOW, 40, FAST)))
                .isEqualTo(new LoadDriver.BurstRecovery(34L, false, false));
    }

    @Test
    void a_burst_whose_session_close_was_not_seen_is_judged_open_ended() {
        // The run ended before the driver saw the session close: as before session closes were recorded
        var burst = new LoadDriver.Burst(at(0), at(6));

        assertThat(LoadDriver.burstRecovery(burst, buckets(0, SLOW, 250, FAST)))
                .isEqualTo(new LoadDriver.BurstRecovery(244L, false, false));
        assertThat(LoadDriver.burstRecovery(burst, buckets(0, SLOW)))
                .isEqualTo(new LoadDriver.BurstRecovery(null, false, false));
    }

    @Test
    void an_empty_session_tail_no_longer_fails_the_steady_state_check() {
        // Short sessions at a fast clock: each lies wholly inside its burst's exclusion, so the bursts' recovery decides.
        // Burst 2's session ended with no order placed after its end booked; the next booked bucket is the next session's
        var bursts  = List.of(new LoadDriver.Burst(at(0), at(6), at(16)),
                              new LoadDriver.Burst(at(100), at(106), at(116)),
                              new LoadDriver.Burst(at(350), at(356), at(366)));
        var buckets = buckets(0, SLOW, 10, FAST,
                              100, SLOW,
                              350, FAST, 360, FAST);

        var result = LoadDriver.steadyState(buckets, bursts, null, null);

        assertThat(result.get("judgedBy")).isEqualTo("burst recovery (no bucket outside the bursts)");
        assertThat(result.get("recoverySeconds")).isEqualTo(List.of(4L, 4L));
        assertThat(result.get("recoveredBySessionClose")).isEqualTo(List.of(at(100).toString()));
        assertThat(result.get("passed")).isEqualTo(true);
    }
}
