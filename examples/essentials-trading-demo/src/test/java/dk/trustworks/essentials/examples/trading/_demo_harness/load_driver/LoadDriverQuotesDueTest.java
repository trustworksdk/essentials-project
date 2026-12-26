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

import java.time.*;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F-4 on the exchange: the quote check measures from the later of the exchange answering again and its market's next
 * open. The restarted exchange simulator resumes its clock from its last stored event, so it can come back at an earlier
 * simulated time with its market closed - here Sunday evening New York, after a stop on Monday's open.
 */
class LoadDriverQuotesDueTest {
    private static final ZoneId                   NEW_YORK = ZoneId.of("America/New_York");
    private static final String                   SESSION  = "09:30-16:00";
    private static final double                   SPEED    = 1440;
    /** Monday 2030-01-14 and Tuesday 2030-01-15 are business days, cut off at 17:00 New York. */
    private static final Map<LocalDate, Instant> CUTOFFS  = Map.of(LocalDate.parse("2030-01-14"), newYork("2030-01-14T17:00"),
                                                                   LocalDate.parse("2030-01-15"), newYork("2030-01-15T17:00"));
    private static final Instant                  ANSWERED = Instant.parse("2026-12-25T05:18:45Z");

    private static Instant newYork(String localDateTime) {
        return LocalDateTime.parse(localDateTime).atZone(NEW_YORK).toInstant();
    }

    @Test
    void a_clock_rewound_to_sunday_evening_waits_for_mondays_open() {
        var sundayEvening = newYork("2030-01-13T19:11");
        var nextOpen      = LoadDriver.nextTradingOpen(sundayEvening, NEW_YORK, CUTOFFS, SESSION);
        var after         = new LoadDriver.ClockReading(sundayEvening, SPEED, ANSWERED.plusSeconds(1));

        var due = LoadDriver.quotesDueFrom(ANSWERED, after, nextOpen);

        assertThat(nextOpen).isEqualTo(newYork("2030-01-14T09:30"));
        // 14 h 19 min simulated at 1440x is 35.8 real seconds after the reading
        assertThat(Duration.between(ANSWERED, due).toMillis()).isEqualTo(1_000 + 35_791);
    }

    @Test
    void a_market_open_at_the_restart_is_measured_from_the_exchange_answering() {
        var mondayMorning = newYork("2030-01-14T09:31");
        var nextOpen      = LoadDriver.nextTradingOpen(mondayMorning, NEW_YORK, CUTOFFS, SESSION);

        assertThat(nextOpen).isEqualTo(mondayMorning);
        assertThat(LoadDriver.quotesDueFrom(ANSWERED, new LoadDriver.ClockReading(mondayMorning, SPEED, ANSWERED.plusSeconds(1)), nextOpen))
                .isEqualTo(ANSWERED);
    }

    @Test
    void without_a_clock_reading_after_the_restart_it_is_measured_from_the_exchange_answering() {
        assertThat(LoadDriver.quotesDueFrom(ANSWERED, null, null)).isEqualTo(ANSWERED);
    }

    @Test
    void after_the_session_closes_the_next_open_is_the_next_business_days_session() {
        assertThat(LoadDriver.nextTradingOpen(newYork("2030-01-14T16:00"), NEW_YORK, CUTOFFS, SESSION)).isEqualTo(newYork("2030-01-15T09:30"));
        assertThat(LoadDriver.nextTradingOpen(newYork("2030-01-15T16:30"), NEW_YORK, CUTOFFS, SESSION)).isNull();
    }

    @Test
    void without_a_session_the_market_opens_at_the_business_days_midnight() {
        assertThat(LoadDriver.nextTradingOpen(newYork("2030-01-13T19:11"), NEW_YORK, CUTOFFS, "none")).isEqualTo(newYork("2030-01-14T00:00"));
        assertThat(LoadDriver.nextTradingOpen(newYork("2030-01-14T16:30"), NEW_YORK, CUTOFFS, "none")).isEqualTo(newYork("2030-01-14T16:30"));
    }
}
