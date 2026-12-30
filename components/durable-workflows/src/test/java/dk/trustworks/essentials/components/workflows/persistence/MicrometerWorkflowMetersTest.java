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
package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.workflows.*;
import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static dk.trustworks.essentials.components.workflows.persistence.MicrometerWorkflowMeters.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class MicrometerWorkflowMetersTest {
    private static final WorkflowName TYPE = WorkflowName.of("OrderLifecycle");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AtomicReference<Map<WorkflowType, Map<WorkflowInstanceStatus, Long>>> counts = new AtomicReference<>(Map.of());
    private final AtomicInteger                                                         reads  = new AtomicInteger();
    private MicrometerWorkflowMeters meters;

    @BeforeEach
    void setUp() {
        meters = new MicrometerWorkflowMeters(registry, () -> {
            reads.incrementAndGet();
            return counts.get();
        }, Duration.ofHours(1));
    }

    @AfterEach
    void tearDown() {
        meters.stop();
    }

    private double counter(String name, String... tags) {
        var counter = registry.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    private Double instances(String type, int version, WorkflowInstanceStatus status) {
        var gauge = registry.find(INSTANCES_METRIC).tags(TYPE_TAG, type, VERSION_TAG, Integer.toString(version), STATUS_TAG, status.name()).gauge();
        return gauge == null ? null : gauge.value();
    }

    @Test
    void counts_transitions_per_type_and_outcome_with_one_cached_counter_each() {
        meters.transition(TYPE, TRANSITION_APPLIED);
        meters.transition(TYPE, TRANSITION_APPLIED);
        meters.transition(TYPE, TRANSITION_LIMIT);
        meters.transition(WorkflowName.of("Other"), TRANSITION_APPLIED);

        assertThat(counter(TRANSITIONS_METRIC, TYPE_TAG, "OrderLifecycle", OUTCOME_TAG, TRANSITION_APPLIED)).isEqualTo(2);
        assertThat(counter(TRANSITIONS_METRIC, TYPE_TAG, "OrderLifecycle", OUTCOME_TAG, TRANSITION_LIMIT)).isEqualTo(1);
        assertThat(counter(TRANSITIONS_METRIC, TYPE_TAG, "Other", OUTCOME_TAG, TRANSITION_APPLIED)).isEqualTo(1);
        assertThat(registry.find(TRANSITIONS_METRIC).counters()).hasSize(3);
    }

    @Test
    void counts_activity_attempts_per_type_activity_and_outcome() {
        meters.activityAttempt(TYPE, "Accounts.Reserve", ATTEMPT_RETRIED);
        meters.activityAttempt(TYPE, "Accounts.Reserve", ATTEMPT_RETRIED);
        meters.activityAttempt(TYPE, "Accounts.Reserve", ATTEMPT_COMPLETED);
        meters.activityAttempt(TYPE, "Accounts.Release", ATTEMPT_TIMED_OUT);

        assertThat(counter(ACTIVITY_ATTEMPTS_METRIC, TYPE_TAG, "OrderLifecycle", ACTIVITY_TAG, "Accounts.Reserve", OUTCOME_TAG, ATTEMPT_RETRIED)).isEqualTo(2);
        assertThat(counter(ACTIVITY_ATTEMPTS_METRIC, TYPE_TAG, "OrderLifecycle", ACTIVITY_TAG, "Accounts.Reserve", OUTCOME_TAG, ATTEMPT_COMPLETED)).isEqualTo(1);
        assertThat(counter(ACTIVITY_ATTEMPTS_METRIC, TYPE_TAG, "OrderLifecycle", ACTIVITY_TAG, "Accounts.Release", OUTCOME_TAG, ATTEMPT_TIMED_OUT)).isEqualTo(1);
    }

    @Test
    void counts_transition_retries_per_type() {
        meters.transitionRetry(TYPE);
        meters.transitionRetry(TYPE);

        assertThat(counter(TRANSITION_RETRIES_METRIC, TYPE_TAG, "OrderLifecycle")).isEqualTo(2);
    }

    @Test
    void the_instances_gauge_shows_the_last_refresh_and_never_reads_on_a_scrape() {
        counts.set(Map.of(WorkflowType.of("OrderLifecycle", 1), Map.of(WorkflowInstanceStatus.RUNNING, 3L, WorkflowInstanceStatus.COMPLETED, 7L),
                          WorkflowType.of("OrderLifecycle", 2), Map.of(WorkflowInstanceStatus.VERSION_MISSING, 1L)));
        meters.refreshInstances();
        assertThat(reads).hasValue(1);

        assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.RUNNING)).isEqualTo(3.0);
        assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.COMPLETED)).isEqualTo(7.0);
        assertThat(instances("OrderLifecycle", 2, WorkflowInstanceStatus.VERSION_MISSING)).isEqualTo(1.0);
        registry.getMeters().forEach(Meter::measure);
        assertThat(reads).as("a scrape reads the cached values").hasValue(1);

        // a (type, version, status) with no instances left is removed; a changed count is replaced
        counts.set(Map.of(WorkflowType.of("OrderLifecycle", 1), Map.of(WorkflowInstanceStatus.COMPLETED, 10L)));
        meters.refreshInstances();
        assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.COMPLETED)).isEqualTo(10.0);
        assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.RUNNING)).isNull();
        assertThat(instances("OrderLifecycle", 2, WorkflowInstanceStatus.VERSION_MISSING)).isNull();
    }

    @Test
    void a_failing_refresh_keeps_the_last_values() {
        counts.set(Map.of(WorkflowType.of("OrderLifecycle", 1), Map.of(WorkflowInstanceStatus.RUNNING, 3L)));
        meters.refreshInstances();
        var failing = new MicrometerWorkflowMeters(registry, () -> {
            throw new IllegalStateException("database down");
        }, Duration.ofHours(1));

        assertThatCode(failing::refreshInstances).doesNotThrowAnyException();
        assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.RUNNING)).isEqualTo(3.0);
    }

    @Test
    void start_refreshes_on_its_schedule_until_stopped() throws InterruptedException {
        var refreshed = new CountDownLatch(3);
        var scheduled = new MicrometerWorkflowMeters(registry, () -> {
            refreshed.countDown();
            return Map.of(WorkflowType.of("OrderLifecycle", 1), Map.of(WorkflowInstanceStatus.RUNNING, 1L));
        }, Duration.ofMillis(20));
        scheduled.start();
        try {
            assertThat(refreshed.await(10, TimeUnit.SECONDS)).isTrue();
            // the latch counts down while reading, before the rows are registered
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(instances("OrderLifecycle", 1, WorkflowInstanceStatus.RUNNING)).isEqualTo(1.0));
        } finally {
            scheduled.stop();
        }
    }

    @Test
    void a_meter_failure_never_reaches_the_caller() {
        var closedRegistryMeters = new MicrometerWorkflowMeters(new FailingRegistry(), Map::of, Duration.ofHours(1));

        assertThatCode(() -> {
            closedRegistryMeters.transition(TYPE, TRANSITION_APPLIED);
            closedRegistryMeters.activityAttempt(TYPE, "A", ATTEMPT_FAILED);
            closedRegistryMeters.transitionRetry(TYPE);
        }).doesNotThrowAnyException();
    }

    @Test
    void refuses_a_non_positive_refresh_interval() {
        assertThatThrownBy(() -> new MicrometerWorkflowMeters(registry, Map::of, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    /** A registry whose counters cannot be registered */
    private static final class FailingRegistry extends SimpleMeterRegistry {
        @Override
        protected Counter newCounter(Meter.Id id) {
            throw new IllegalStateException("registry broken");
        }
    }

    @Test
    void a_registered_version_reports_zero_for_every_status_it_has_no_instances_in() {
        var withTypes = new MicrometerWorkflowMeters(registry, () -> Map.of(WorkflowType.of("Old", 1), Map.of(WorkflowInstanceStatus.VERSION_MISSING, 0L),
                                                                            WorkflowType.of("Order", 1), Map.of(WorkflowInstanceStatus.RUNNING, 3L)),
                                                     () -> List.of(WorkflowType.of("Order", 1), WorkflowType.of("Order", 2)), Duration.ofHours(1));
        withTypes.refreshInstances();
        assertThat(instances("Order", 1, WorkflowInstanceStatus.RUNNING)).isEqualTo(3.0);
        assertThat(instances("Order", 1, WorkflowInstanceStatus.COMPLETED)).isEqualTo(0.0);
        for (var status : WorkflowInstanceStatus.values()) {
            if (status != WorkflowInstanceStatus.VERSION_MISSING) {
                assertThat(instances("Order", 2, status)).as("Order v2 %s", status).isEqualTo(0.0);
            }
        }
        assertThat(instances("Order", 2, WorkflowInstanceStatus.VERSION_MISSING)).isNull();
        withTypes.stop();
    }
}
