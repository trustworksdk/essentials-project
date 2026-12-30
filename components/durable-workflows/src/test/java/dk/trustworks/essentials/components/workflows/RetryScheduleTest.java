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

package dk.trustworks.essentials.components.workflows;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class RetryScheduleTest {
    @Test
    void withNonRetryable_adds_the_types_and_keeps_everything_else() {
        var original = new RetrySchedule(Duration.ofMillis(5), 3.0, Duration.ofSeconds(7), 4, Set.of(IOException.class));

        var copy = original.withNonRetryable(IllegalStateException.class, UncheckedIOException.class);

        assertThat(copy.nonRetryable()).containsExactlyInAnyOrder(IOException.class, IllegalStateException.class, UncheckedIOException.class);
        assertThat(copy.initialDelay()).isEqualTo(Duration.ofMillis(5));
        assertThat(copy.multiplier()).isEqualTo(3.0);
        assertThat(copy.maxDelay()).isEqualTo(Duration.ofSeconds(7));
        assertThat(copy.maxAttempts()).isEqualTo(4);
        assertThat(original.nonRetryable()).containsExactly(IOException.class);
    }

    @Test
    void withNonRetryable_ignores_a_type_already_present() {
        var copy = RetrySchedule.defaults().withNonRetryable(IOException.class).withNonRetryable(IOException.class);

        assertThat(copy.nonRetryable()).containsExactly(IOException.class);
        assertThat(copy.withMaxAttempts(2).nonRetryable()).containsExactly(IOException.class);
    }

    @Test
    void withNonRetryable_rejects_a_null_type() {
        assertThatThrownBy(() -> RetrySchedule.defaults().withNonRetryable(IOException.class, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
