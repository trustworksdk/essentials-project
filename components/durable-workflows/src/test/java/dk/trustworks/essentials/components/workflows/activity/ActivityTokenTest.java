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

package dk.trustworks.essentials.components.workflows.activity;

import dk.trustworks.essentials.components.workflows.*;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

/**
 * Decision G105: the activity token's string form is URL-safe and reads back to the same token.
 */
class ActivityTokenTest {
    @Test
    void the_string_form_is_url_safe_and_parses_back_to_the_same_token() {
        var token = new ActivityToken(WorkflowName.of("Payments/Flow ø"), WorkflowId.of("order 1?&=#./+"), 7, StepId.of("poll.ü/1"), 3);
        var text = token.toString();
        assertThat(text).startsWith("wt1.").matches("[A-Za-z0-9_.-]+").endsWith(".7." + text.split("\\.")[4] + ".3");
        assertThat(ActivityToken.parse(text)).isEqualTo(token);
    }

    @Test
    void parse_refuses_what_is_not_a_token() {
        var valid = new ActivityToken(WorkflowName.of("Flow"), WorkflowId.of("w-1"), 0, StepId.of("s"), 1).toString();
        assertThat(ActivityToken.parse(valid).generation()).isZero();
        for (var text : new String[]{"", "wt1", valid + ".1", valid.replace("wt1.", "wt2."), valid.replace(".0.", ".x."), valid.replace(".0.", ".-1."),
                                     valid.substring(0, valid.length() - 1) + "0", valid.replace(".0.", ".0..")}) {
            assertThatThrownBy(() -> ActivityToken.parse(text)).as(text).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void a_refusal_repeats_no_part_of_the_token() {
        var mac = "c2lnbmF0dXJlLW9mLXRoZS10b2tlbg";
        var signed = new ActivityToken(WorkflowName.of("Payments"), WorkflowId.of("order-4711"), 0, StepId.of("charge"), 1,
                                       new ActivityToken.Signature("key-2026", mac)).toString();
        assertThat(ActivityToken.parse(signed).isSigned()).isTrue();
        for (var refused : new String[]{signed + "\n", signed + " ", signed + ".extra", signed.replace(".0.", ".generation-x."), signed.replace("wt2.", "secret-prefix.")}) {
            var failure = catchThrowable(() -> ActivityToken.parse(refused));
            // No cause: a stack trace prints the message of every cause too
            assertThat(failure).isInstanceOf(IllegalArgumentException.class).hasNoCause();
            assertThat(failure.getMessage()).startsWith("Not an activity token")
                                            .doesNotContain(refused, mac, "key-2026", "order-4711", "generation-x", "secret-prefix");
        }
    }
}
