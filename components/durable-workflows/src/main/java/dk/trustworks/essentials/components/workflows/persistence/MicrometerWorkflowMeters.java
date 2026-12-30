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
import org.slf4j.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The durable workflow engine's Micrometer meters, installed when a {@code MeterRegistry} is given to
 * {@link EventLogDurableWorkflows.Builder#setMeterRegistry}. Every meter is built once and cached per tag combination;
 * none is looked up per call. The instances gauge never queries from a scrape: a daemon thread refreshes it from
 * {@link DurableWorkflowsQueries#countPerVersionAndStatus()} every refresh interval, and a scrape reads the last
 * refresh. A meter failure is logged and swallowed, never failing a transition.
 */
public final class MicrometerWorkflowMeters implements WorkflowMetrics {
    private static final Logger log = LoggerFactory.getLogger(MicrometerWorkflowMeters.class);

    public static final String TYPE_TAG     = "type";
    public static final String OUTCOME_TAG  = "outcome";
    public static final String ACTIVITY_TAG = "activity";
    public static final String VERSION_TAG  = "version";
    public static final String STATUS_TAG   = "status";

    /** Counter of transitions, tags {@value #TYPE_TAG} and {@value #OUTCOME_TAG} (the {@code TRANSITION_*} outcomes) */
    public static final String TRANSITIONS_METRIC        = "essentials.workflow.transitions";
    /** Counter of recorded activity attempts, tags {@value #TYPE_TAG}, {@value #ACTIVITY_TAG} and {@value #OUTCOME_TAG} (the {@code ATTEMPT_*} outcomes) */
    public static final String ACTIVITY_ATTEMPTS_METRIC  = "essentials.workflow.activity.attempts";
    /** Gauge of instances in the instances view, tags {@value #TYPE_TAG}, {@value #VERSION_TAG} and {@value #STATUS_TAG}; refreshed on a schedule */
    public static final String INSTANCES_METRIC          = "essentials.workflow.instances";
    /** Counter of transitions that lost their optimistic append and ran again, tag {@value #TYPE_TAG} */
    public static final String TRANSITION_RETRIES_METRIC = "essentials.workflow.transition.retries";

    /** The transition appended history (counted after its commit) */
    public static final String TRANSITION_APPLIED  = "applied";
    /** The fact was recorded as ignored, was a repeated answer to an attempt that is only logged, or the message was for another generation */
    public static final String TRANSITION_IGNORED  = "ignored";
    /** The transition recorded {@code WorkflowDiverged} */
    public static final String TRANSITION_DIVERGED = "diverged";
    /** The transition threw and was rolled back */
    public static final String TRANSITION_FAILED   = "failed";
    /** The transition broke a workflow limit ({@code WorkflowLimitExceededException}) and was rolled back */
    public static final String TRANSITION_LIMIT    = "limit";
    /** The transition closed its generation with {@code WorkflowContinuedAsNew} and started the next one (phase 8) */
    public static final String TRANSITION_CONTINUED = "continued";

    public static final String ATTEMPT_COMPLETED  = "completed";
    /** The attempt failed and its step failed with it: the last attempt, or a non-retryable failure */
    public static final String ATTEMPT_FAILED     = "failed";
    /** The attempt failed and the next one is scheduled */
    public static final String ATTEMPT_RETRIED    = "retried";
    public static final String ATTEMPT_TIMED_OUT  = "timed_out";
    /** An external attempt lost its lease while running */
    public static final String ATTEMPT_LEASE_LOST = "lease_lost";

    /** How often the instances gauge is refreshed unless the builder says otherwise */
    public static final Duration DEFAULT_INSTANCES_REFRESH_INTERVAL = Duration.ofSeconds(30);

    private final MeterRegistry                                                     registry;
    private final Supplier<Map<WorkflowType, Map<WorkflowInstanceStatus, Long>>>   instanceCounts;
    private final Duration                                                          refreshInterval;
    private final Supplier<List<WorkflowType>>                                      registeredTypes;
    private final ConcurrentHashMap<List<String>, Counter>                          transitions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<List<String>, Counter>                          attempts    = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Counter>                                retries     = new ConcurrentHashMap<>();
    private final MultiGauge                                                        instances;
    private ScheduledExecutorService                                                refresher;

    /**
     * @param registry        the registry the meters are registered with
     * @param instanceCounts  the counts behind the instances gauge, normally {@link DurableWorkflowsQueries#countPerVersionAndStatus()}
     * @param refreshInterval how often the instances gauge is refreshed while started
     */
    MicrometerWorkflowMeters(MeterRegistry registry, Supplier<Map<WorkflowType, Map<WorkflowInstanceStatus, Long>>> instanceCounts, Duration refreshInterval) {
        this(registry, instanceCounts, List::of, refreshInterval);
    }

    /**
     * @param registeredTypes the registered types and versions: each reports 0 for every status it has no instances
     *                        in (G74), so its series do not disappear; normally {@code WorkflowRegistry::types}
     */
    MicrometerWorkflowMeters(MeterRegistry registry, Supplier<Map<WorkflowType, Map<WorkflowInstanceStatus, Long>>> instanceCounts,
                             Supplier<List<WorkflowType>> registeredTypes, Duration refreshInterval) {
        this.registeredTypes = requireNonNull(registeredTypes, "No registeredTypes provided");
        this.registry = requireNonNull(registry, "No registry provided");
        this.instanceCounts = requireNonNull(instanceCounts, "No instanceCounts provided");
        this.refreshInterval = requireNonNull(refreshInterval, "No refreshInterval provided");
        if (refreshInterval.isZero() || refreshInterval.isNegative()) {
            throw new IllegalArgumentException("The instances gauge refresh interval must be positive");
        }
        this.instances = MultiGauge.builder(INSTANCES_METRIC).description("Workflow instances in the instances view per type, version and status").register(registry);
    }

    @Override
    public void transition(WorkflowName type, String outcome) {
        try {
            var key = List.of(type.toString(), outcome);
            var counter = transitions.get(key);
            if (counter == null) {
                counter = transitions.computeIfAbsent(key, k -> Counter.builder(TRANSITIONS_METRIC).description("Workflow transitions")
                                                                       .tag(TYPE_TAG, k.get(0)).tag(OUTCOME_TAG, k.get(1)).register(registry));
            }
            counter.increment();
        } catch (RuntimeException e) {
            log.warn("Recording a transition of {} ({}) failed", type, outcome, e);
        }
    }

    @Override
    public void activityAttempt(WorkflowName type, String activityType, String outcome) {
        try {
            var key = List.of(type.toString(), activityType, outcome);
            var counter = attempts.get(key);
            if (counter == null) {
                counter = attempts.computeIfAbsent(key, k -> Counter.builder(ACTIVITY_ATTEMPTS_METRIC).description("Workflow activity attempts")
                                                                    .tag(TYPE_TAG, k.get(0)).tag(ACTIVITY_TAG, k.get(1)).tag(OUTCOME_TAG, k.get(2))
                                                                    .register(registry));
            }
            counter.increment();
        } catch (RuntimeException e) {
            log.warn("Recording an attempt of activity {} of {} ({}) failed", activityType, type, outcome, e);
        }
    }

    @Override
    public void transitionRetry(WorkflowName type) {
        try {
            var key = type.toString();
            var counter = retries.get(key);
            if (counter == null) {
                counter = retries.computeIfAbsent(key, k -> Counter.builder(TRANSITION_RETRIES_METRIC).description("Workflow transitions retried after an optimistic conflict")
                                                                   .tag(TYPE_TAG, k).register(registry));
            }
            counter.increment();
        } catch (RuntimeException e) {
            log.warn("Recording a transition retry of {} failed", type, e);
        }
    }

    /**
     * Reads the instance counts once and replaces the gauge's rows with them: every status of a registered version
     * reports its count, 0 when it has none (G74); a combination of an unregistered version with no instances left is
     * removed. Called by the refresh thread; never by a scrape.
     */
    void refreshInstances() {
        try {
            var rows = new ArrayList<MultiGauge.Row<?>>();
            var counts = new LinkedHashMap<WorkflowType, Map<WorkflowInstanceStatus, Long>>();
            instanceCounts.get().forEach((type, perStatus) -> counts.put(type, new EnumMap<>(perStatus)));
            for (var type : registeredTypes.get()) {
                var perStatus = counts.computeIfAbsent(type, k -> new EnumMap<>(WorkflowInstanceStatus.class));
                for (var status : WorkflowInstanceStatus.values()) {
                    if (status != WorkflowInstanceStatus.VERSION_MISSING) {
                        perStatus.putIfAbsent(status, 0L);
                    }
                }
            }
            counts.forEach((type, perStatus) -> perStatus.forEach((status, count) -> rows.add(
                    MultiGauge.Row.of(Tags.of(TYPE_TAG, type.name().toString(), VERSION_TAG, Integer.toString(type.version()), STATUS_TAG, status.name()), count))));
            instances.register(rows, true);
        } catch (RuntimeException e) {
            log.warn("Refreshing the {} gauge failed; it keeps its last values", INSTANCES_METRIC, e);
        }
    }

    @Override
    public synchronized void start() {
        if (refresher != null) {
            return;
        }
        refresher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "workflow-instances-gauge");
            thread.setDaemon(true);
            return thread;
        });
        refresher.scheduleWithFixedDelay(this::refreshInstances, 0, refreshInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (refresher != null) {
            refresher.shutdownNow();
            refresher = null;
        }
    }
}
