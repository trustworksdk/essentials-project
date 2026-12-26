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

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Arrays;

/**
 * The fault a load-driver run runs under (design phase 6 §10). {@code run-faults.sh}, the docs and the report name a fault
 * by its {@link #code()}, so the code is what {@code --fault=} takes, what the report writes and what the log shows.
 */
public enum Fault {
    /** No fault: a plain load run. */
    NONE("none"),
    /** Damaged, duplicated and reordered webhook copies from both simulators for the whole run. */
    DELIVERY_FAULTS("F-1"),
    /** Every instance answers its webhooks {@code 503} for {@code faultDuration} from the open of {@code faultAtDay}. */
    WEBHOOK_OUTAGE("F-2"),
    /** {@code run-faults.sh} kills one brokerage instance at the open of {@code faultAtDay} and starts it again. */
    INSTANCE_KILL("F-3"),
    /** {@code run-faults.sh} restarts the {@code faultTarget} simulator (exchange or gateway) at the open of {@code faultAtDay}. */
    SIMULATOR_RESTART("F-4"),
    /** Reconciliation breaks seeded by the simulators, each to be found one for one and turned into a case. */
    RECONCILIATION_BREAKS("F-5");

    private final String code;

    Fault(String code) {
        this.code = code;
    }

    /**
     * The fault's id in {@code run-faults.sh} and the design: {@code none} or {@code F-1}..{@code F-5}.
     */
    @JsonValue
    public String code() {
        return code;
    }

    /**
     * @throws IllegalArgumentException when {@code code} names no fault
     */
    public static Fault ofCode(String code) {
        return Arrays.stream(values())
                     .filter(fault -> fault.code.equals(code))
                     .findFirst()
                     .orElseThrow(() -> new IllegalArgumentException("fault must be one of " + Arrays.stream(values()).map(Fault::code).toList() + ", got '" + code + "'"));
    }

    @Override
    public String toString() {
        return code;
    }
}
