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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.persistence.WorkflowJson;
import dk.trustworks.essentials.types.Amount;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G4's JSON equality on requests holding a {@code NumberType}. Found by E3 (the webshop order workflow): its capture
 * request carries an {@code Amount}, whose serializer writes {@code writeNumber(String)}; {@code valueToTree} refused
 * that, so every transition that re-issued the open step (a signal arriving while the gateway call ran) failed and
 * the instance never moved again.
 */
class RequestEqualityTest {
    record Capture(String orderId, Amount amount) {
    }

    private final RequestEquality equality = RequestEquality.json(WorkflowJson.mapper());

    @Test
    void a_request_holding_an_amount_equals_its_reissue() {
        assertThat(equality.equal(new Capture("o-1", Amount.of("1999.50")), new Capture("o-1", Amount.of("1999.50")))).isTrue();
    }

    @Test
    void a_different_amount_is_a_different_request() {
        assertThat(equality.equal(new Capture("o-1", Amount.of("1999.50")), new Capture("o-1", Amount.of("1999.51")))).isFalse();
    }

    @Test
    void the_tree_holds_the_amount_as_the_history_writes_it() {
        assertThat(WorkflowJson.toTree(new Capture("o-1", Amount.of("1999.50"))).get("amount").decimalValue())
                .isEqualByComparingTo("1999.50");
    }

    /** A request without a NumberType never leaves the fast path: this mapper fails the test if it is asked for a string. */
    @Test
    void a_plain_request_is_compared_without_writing_a_string() {
        var noStrings = new tools.jackson.databind.ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) {
                throw new AssertionError("slow path taken for " + value);
            }
        };
        record Plain(String orderId, long quantity) {
        }
        assertThat(RequestEquality.json(noStrings).equal(new Plain("o-1", 2), new Plain("o-1", 2))).isTrue();
    }
}
