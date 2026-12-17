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

package dk.trustworks.essentials.examples.trading._durable_workflows;

import dk.trustworks.essentials.examples.trading.config.TradingDemoSchema;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The one record both sides of the gate write: a row in {@code wfgate_steps} per step executed, stamped with
 * {@code clock_timestamp()} inside the step's own transaction. E2's stub activities and the baseline's handlers call
 * {@link #record} for the same steps, so step-to-step latency and throughput are read from one table for both
 * ({@link GateMeasurements}). It joins the caller's transaction: a step rolled back leaves no row.
 */
@WorkflowGate
@Component
public class StepJournal {
    public static final String TABLE = "wfgate_steps";

    public enum Mode {E2, BASELINE}

    private final JdbcTemplate jdbc;

    public StepJournal(JdbcTemplate jdbc) {
        this.jdbc = requireNonNull(jdbc, "No jdbc provided");
        TradingDemoSchema.ddl(jdbc, "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n" +
                                    "    order_id TEXT        NOT NULL,\n" +
                                    "    mode     TEXT        NOT NULL,\n" +
                                    "    step     TEXT        NOT NULL,\n" +
                                    "    at       TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()\n" +
                                    ")");
    }

    public void record(String orderId, Mode mode, String step) {
        jdbc.update("INSERT INTO " + TABLE + " (order_id, mode, step) VALUES (?, ?, ?)", orderId, mode.name(), step);
    }
}
