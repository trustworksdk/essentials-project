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

import dk.trustworks.essentials.components.eventlog.processor.EventLogAggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlCreateSchemaApplier;
import dk.trustworks.essentials.components.foundation.schema.SchemaOwnership;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWorkException;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.shadow.ShadowRun;
import org.slf4j.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The persistent {@link DurableWorkflows}: history on the event log ({@link EventLogHistoryStore}), work through one
 * durable queue {@code wf:<name>} per workflow type, and every transition one unit of work.
 * <p>
 * <b>A transition</b> joins the caller's unit of work ({@code start}, {@code signal}, {@code cancel}, {@code terminate})
 * or runs in the queue handler's ({@link RunActivity}, {@link FireTimer}, {@link Resume}), whose acknowledgement commits
 * in the same transaction. Its statements, in order:
 * <ol>
 *     <li>lock the instance's {@code wf_instance_heads} row ({@code start} inserts it), which serialises the
 *     transitions of one instance and tells the current generation; a queue message for another generation is
 *     acknowledged and ignored (decision G3)</li>
 *     <li>load the history</li>
 *     <li>for a {@link RunActivity}: run the transactional activity in a savepoint of its own, so a failing activity
 *     leaves no write behind and its failure can still be recorded</li>
 *     <li>the {@link TransitionLoop}: fold, decide, append the fact and the effects' history entries</li>
 *     <li>enqueue a {@link RunActivity} per scheduled step and a {@link FireTimer} per started timer (delivery delay =
 *     the time left to its due time)</li>
 * </ol>
 * The whole transition runs in a savepoint: any exception rolls everything it did back before it propagates, even
 * when the caller goes on to commit its own unit of work. A lost optimistic append (another writer of the stream) is
 * retried from the first statement up to {@link Builder#setMaxTransitionAttempts(int)} times, then left to the queue's
 * redelivery or the caller.
 * <p>
 * {@code CausationContext} is bound around every queue-driven transition to the history entry that caused it (the
 * {@code ActivityScheduled} of a {@link RunActivity}, the {@code TimerStarted} of a {@link FireTimer}), so events a
 * transactional activity appends, and the workflow's own entries, record it as their cause. {@code start},
 * {@code signal} and {@code cancel} keep the caller's context.
 * <p>
 * <b>Phase 3 limits.</b> Only transactional activities ({@code @WorkflowActivity(transactional = true)}) run; an
 * external or asynchronous activity, or a rollback-only one, is refused by {@link #start()}. Retries of a
 * transactional activity follow its {@code RetrySchedule} ({@code ActivityAttemptFailed}, the next attempt queued with
 * the backoff as delivery delay); the attempt timeout and leases come with external activities (phase 4).
 */
public final class EventLogDurableWorkflows implements DurableWorkflows, Lifecycle {
    private static final Logger log = LoggerFactory.getLogger(EventLogDurableWorkflows.class);

    /** Prefix of every workflow type's queue */
    public static final String QUEUE_NAME_PREFIX = "wf:";

    /** Metadata key of a queue message's workflow id */
    public static final String WORKFLOW_ID_METADATA_KEY   = "workflowId";
    /** Metadata key of a queue message's position: the size of the history after the entry that queued it */
    public static final String HISTORY_ORDER_METADATA_KEY = "historyOrder";

    private static final String TRANSITION_SAVEPOINT = "wf_transition";
    private static final String ACTIVITY_SAVEPOINT   = "wf_activity";

    private final WorkflowRegistry                                       registry;
    private final EventLogHistoryStore                                   historyStore;
    private final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork>      unitOfWorkFactory;
    private final DurableQueues                                          durableQueues;
    private final Clock                                                  clock;
    private final RedeliveryPolicy                                       redeliveryPolicy;
    private final int                                                    parallelConsumers;
    private final int                                                    maxTransitionAttempts;
    private final TransitionLoop                                         loop;
    private final Map<WorkflowName, DurableQueueConsumer>                consumers = new ConcurrentHashMap<>();
    private volatile TransitionSeams                                     seams     = TransitionSeams.NONE;
    private volatile boolean                                             started;

    private EventLogDurableWorkflows(Builder builder) {
        this.registry = requireNonNull(builder.registry, "No registry provided");
        requireNonNull(builder.eventStore, "No eventStore provided");
        this.historyStore = new EventLogHistoryStore(builder.eventStore);
        this.unitOfWorkFactory = builder.eventStore.getUnitOfWorkFactory();
        this.durableQueues = requireNonNull(builder.durableQueues, "No durableQueues provided");
        this.clock = requireNonNull(builder.clock, "No clock provided");
        this.redeliveryPolicy = requireNonNull(builder.redeliveryPolicy, "No redeliveryPolicy provided");
        this.parallelConsumers = builder.parallelConsumers;
        this.maxTransitionAttempts = builder.maxTransitionAttempts;
        this.loop = new TransitionLoop(historyStore, registry, RequestEquality.json(WorkflowJson.mapper()),
                                       requireNonNull(builder.determinism, "No determinism provided"));
        if (requireNonNull(builder.schemaOwnership, "No schemaOwnership provided") == SchemaOwnership.COMPONENT) {
            PostgresqlCreateSchemaApplier.applyOwnSchema(unitOfWorkFactory, new DurableWorkflowsSchemaContributor());
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * @return {@code wf:<name>}
     */
    public static QueueName queueName(WorkflowName name) {
        return QueueName.of(QUEUE_NAME_PREFIX + requireNonNull(name, "No name provided"));
    }

    /** Test seam, see {@link TransitionSeams} */
    void seams(TransitionSeams seams) {
        this.seams = requireNonNull(seams, "No seams provided");
    }

    public EventLogHistoryStore historyStore() {
        return historyStore;
    }

    // ------------------------------------------------------------------------------------------------ lifecycle

    /**
     * Refuses activities this phase cannot run, registers every registered workflow type's {@code wf_<name>}
     * aggregate type and starts a consumer on its queue.
     *
     * @throws UnsupportedOperationException for an external, asynchronous or rollback-only activity
     */
    @Override
    public synchronized void start() {
        if (started) {
            return;
        }
        registry.activities().forEach(EventLogDurableWorkflows::refuseUnsupported);
        for (var type : registry.types()) {
            if (consumers.containsKey(type.name())) {
                continue;
            }
            historyStore.register(type.name());
            var name = type.name();
            consumers.put(name, durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                                               .setConsumerName("workflows-" + name)
                                                                               .setQueueName(queueName(name))
                                                                               .setRedeliveryPolicy(redeliveryPolicy)
                                                                               .setParallelConsumers(parallelConsumers)
                                                                               .setQueueMessageHandler(message -> handle(name, message))
                                                                               .build()));
        }
        started = true;
        log.info("Started durable workflows for {}", consumers.keySet());
    }

    @Override
    public synchronized void stop() {
        consumers.values().forEach(DurableQueueConsumer::cancel);
        consumers.clear();
        started = false;
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    private static void refuseUnsupported(RegisteredActivity activity) {
        var annotation = activity.annotation();
        if (!annotation.transactional() || activity.activity() instanceof AsyncActivity<?>) {
            throw new UnsupportedOperationException("Activity '" + activity.activityType() + "' (" + activity.activity().getClass().getName() +
                                                    ") is an external or asynchronous activity, which the durable workflows engine runs from phase 4 on. " +
                                                    "Only @WorkflowActivity(transactional = true) activities implementing Activity run in phase 3");
        }
        if (annotation.rollbackOnly()) {
            throw new UnsupportedOperationException("Activity '" + activity.activityType() + "' is rollbackOnly, which the durable workflows engine runs from phase 5 on");
        }
    }

    // ------------------------------------------------------------------------------------------------ API

    @Override
    public WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input) {
        var latest = registry.latest(typeOf(definition).name()).orElseThrow();
        return startTransition(latest.type(), id, input);
    }

    @Override
    public WorkflowType start(WorkflowType type, WorkflowId id, Object input) {
        requireNonNull(type, "No type provided");
        registry.definition(type).orElseThrow(() -> new IllegalArgumentException("Workflow type " + type.name() + " version " + type.version() + " is not registered"));
        return startTransition(type, id, input);
    }

    /**
     * {@code start} is idempotent by id and input (decision G3): the head row is inserted, and when it already exists
     * the recorded input is compared as JSON (G4) with the given one.
     */
    private WorkflowType startTransition(WorkflowType type, WorkflowId id, Object input) {
        requireNonNull(id, "No id provided");
        var definition = registry.definition(type).orElseThrow();
        return inUnitOfWork(() -> transition(type.name(), id, true, Optional.empty(), tx -> {
            if (!tx.inserted) {
                var started = tx.view.size() == 0 ? null : (WorkflowStarted) tx.history.getFirst();
                if (started == null) {
                    throw new IllegalStateException("Workflow " + type.name() + "/" + id + " has a head row but no history");
                }
                if (!RequestEquality.json(WorkflowJson.mapper()).equal(started.input(), input)) {
                    throw new IllegalStateException("Workflow " + type.name() + "/" + id + " is already started with a different input: " +
                                                    started.input() + ", not " + input);
                }
                return started.type();
            }
            var result = loop.transition(definition, id, new Fact.Started(input), tx.at, tx.history);
            tx.appended(result);
            return type;
        }));
    }

    @Override
    public void signal(WorkflowName type, WorkflowId id, Object signal) {
        requireNonNull(signal, "No signal provided");
        factTransition(type, id, new Fact.SignalReceived(signal));
    }

    @Override
    public void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal) {
        signal(typeOf(definition).name(), id, signal);
    }

    @Override
    public void cancel(WorkflowName type, WorkflowId id, String reason) {
        factTransition(type, id, new Fact.CancelRequested(reason));
    }

    @Override
    public void cancel(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, String reason) {
        cancel(typeOf(definition).name(), id, reason);
    }

    @Override
    public void terminate(WorkflowName type, WorkflowId id, String reason) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        inUnitOfWork(() -> transition(type, id, false, Optional.empty(), tx -> {
            requireExisting(type, id, tx);
            loop.terminate(type, id, reason, tx.at, tx.history);
            seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
            return null;
        }));
    }

    @Override
    public Optional<WorkflowStatus> status(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return inUnitOfWork(() -> {
            var generation = readGeneration(type, id, false);
            if (generation.isEmpty()) {
                return Optional.empty();
            }
            var view = HistoryView.of(historyStore.load(type, id));
            if (view.type().isEmpty()) {
                return Optional.empty();
            }
            var current = view.openSteps().stream().findFirst().map(ActivityScheduled::step).orElse(null);
            return Optional.of(new WorkflowStatus(view.type().get(), id, generation.get(), view.status(), current,
                                                  view.startedAt().orElse(null), view.lastTransitionAt().orElse(null)));
        });
    }

    @Override
    public Optional<WorkflowStatus> status(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id) {
        return status(typeOf(definition).name(), id);
    }

    @Override
    public void completeActivity(WorkflowName type, WorkflowId id, StepId step, int attempt, Object result) {
        throw new UnsupportedOperationException("Asynchronous activities arrive in phase 4");
    }

    @Override
    public void failActivity(WorkflowName type, WorkflowId id, StepId step, int attempt, Failure failure) {
        throw new UnsupportedOperationException("Asynchronous activities arrive in phase 4");
    }

    @Override
    public ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition) {
        return ShadowRun.of(registry.latest(typeOf(definition).name()).orElseThrow());
    }

    @Override
    public ShadowRun shadow(WorkflowName type, WorkflowId id) {
        throw new UnsupportedOperationException("A shadow run from a live instance arrives in phase 8");
    }

    // ------------------------------------------------------------------------------------------------ queue

    private void handle(WorkflowName name, QueuedMessage message) {
        var payload = message.getMessage().getPayload();
        inUnitOfWork(() -> {
            switch (payload) {
                case RunActivity run -> runActivity(name, run);
                case FireTimer fire -> fireTimer(name, fire);
                case Resume resume -> resume(name, resume);
                default -> throw new IllegalStateException("Queue " + queueName(name) + " carries a message of type " +
                                                           payload.getClass().getName() + ", which is not a workflow message");
            }
            return null;
        });
    }

    private void runActivity(WorkflowName name, RunActivity run) {
        transition(name, run.workflowId(), false, Optional.of(run.generation()), tx -> {
            if (tx.ignored) {
                return null;
            }
            var view = tx.view;
            if (view.isStopped() || !view.isOpen(run.stepId()) || view.currentAttempt(run.stepId()) != run.attempt()) {
                log.debug("Ignoring {} of {}: the step is no longer open at this attempt", run, name);
                return null;
            }
            var scheduled = view.scheduled(run.stepId()).orElseThrow();
            // G5: an activity type that is not registered is an engine-level failure, left to the queue's RedeliveryPolicy
            var activity = registry.activity(scheduled.activityType())
                                   .orElseThrow(() -> new IllegalStateException("Workflow " + name + "/" + run.workflowId() + " step '" + run.stepId() +
                                                                                "' needs activity type '" + scheduled.activityType() +
                                                                                "', which is not registered in this deployment"));
            refuseUnsupported(activity);
            var definition = definitionOf(name, run.workflowId(), view);
            return CausationContext.where(tx.eventIdOf(scheduled)).call(() -> {
                var handle = unitOfWorkFactory.getRequiredUnitOfWork().handle();
                Object result = null;
                Exception failure = null;
                handle.savepoint(ACTIVITY_SAVEPOINT);
                try {
                    @SuppressWarnings("unchecked")
                    var executable = (Activity<Object, Object>) activity.activity();
                    result = executable.execute(scheduled.request(), new TransactionalActivityContext(view.type().orElseThrow(), run.workflowId(),
                                                                                                       run.stepId(), run.attempt()));
                    handle.release(ACTIVITY_SAVEPOINT);
                } catch (Exception e) {
                    // JDBI forgets a savepoint once rolled back to; PostgreSQL drops it at commit
                    handle.rollbackToSavepoint(ACTIVITY_SAVEPOINT);
                    failure = e;
                }
                seams.reached(TransitionSeams.Point.ACTIVITY_EXECUTED);
                if (failure == null) {
                    tx.appended(loop.transition(definition, run.workflowId(), new Fact.ActivityCompleted(run.stepId(), result), tx.at, tx.history));
                    return null;
                }
                var retry = scheduled.options().retry();
                var failed = failure;
                var nonRetryable = retry.nonRetryable().stream().anyMatch(t -> t.isInstance(failed));
                if (nonRetryable || run.attempt() >= retry.maxAttempts()) {
                    log.debug("Step '{}' of {}/{} failed at attempt {}: {}", run.stepId(), name, run.workflowId(), run.attempt(), failure.toString());
                    tx.appended(loop.transition(definition, run.workflowId(), new Fact.ActivityFailed(run.stepId(), Failure.of(failure)), tx.at, tx.history));
                    return null;
                }
                var delay = backoff(retry, run.attempt());
                var attemptFailed = new ActivityAttemptFailed(run.stepId(), run.attempt(), Failure.of(failure), tx.at.plus(delay), tx.at);
                historyStore.append(name, run.workflowId(), tx.history.size(), List.of(attemptFailed));
                seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
                enqueue(name, run.workflowId(), tx.history.size(), new RunActivity(run.workflowId(), tx.generation, run.stepId(), run.attempt() + 1), delay);
                seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
                return null;
            });
        });
    }

    private void fireTimer(WorkflowName name, FireTimer fire) {
        transition(name, fire.workflowId(), false, Optional.of(fire.generation()), tx -> {
            if (tx.ignored) {
                return null;
            }
            var view = tx.view;
            var dueAt = view.pendingTimers().get(fire.timerId());
            if (view.isStopped() || dueAt == null || !dueAt.equals(fire.dueAt())) {
                log.debug("Ignoring {} of {}: the timer is not pending with this due time", fire, name);
                return null;
            }
            var definition = definitionOf(name, fire.workflowId(), view);
            var startedEntry = tx.lastEntry(e -> e instanceof TimerStarted s && s.timer().equals(fire.timerId()));
            return CausationContext.where(startedEntry).call(() -> {
                tx.appended(loop.transition(definition, fire.workflowId(), new Fact.TimerFired(fire.timerId()), tx.at, tx.history));
                return null;
            });
        });
    }

    private void resume(WorkflowName name, Resume resume) {
        transition(name, resume.workflowId(), false, Optional.of(resume.generation()), tx -> {
            if (tx.ignored || tx.view.isStopped()) {
                return null;
            }
            var order = tx.history.size();
            for (var open : tx.view.openSteps()) {
                enqueue(name, resume.workflowId(), order, new RunActivity(resume.workflowId(), tx.generation, open.step(), tx.view.currentAttempt(open.step())), Duration.ZERO);
            }
            tx.view.pendingTimers().forEach((timer, dueAt) -> enqueue(name, resume.workflowId(), order, new FireTimer(resume.workflowId(), tx.generation, timer, dueAt),
                                                                      delayUntil(dueAt)));
            seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------ transition core

    private void factTransition(WorkflowName type, WorkflowId id, Fact fact) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        inUnitOfWork(() -> transition(type, id, false, Optional.empty(), tx -> {
            requireExisting(type, id, tx);
            if (tx.view.isStopped()) {
                throw new IllegalStateException("Workflow " + type + "/" + id + " is " + tx.view.status() + "; " +
                                                fact.getClass().getSimpleName() + " refused");
            }
            tx.appended(loop.transition(definitionOf(type, id, tx.view), id, fact, tx.at, tx.history));
            return null;
        }));
    }

    private static void requireExisting(WorkflowName type, WorkflowId id, Tx tx) {
        if (tx.generation < 0 || tx.history.isEmpty()) {
            throw new IllegalStateException("Workflow " + type + "/" + id + " does not exist");
        }
    }

    /**
     * One transition: savepoint, head row, history, {@code body}, then the queue messages for what the body appended.
     * Retried on a lost optimistic append; every failure rolls back to the savepoint before it propagates.
     */
    private <R> R transition(WorkflowName type, WorkflowId id, boolean insertHead, Optional<Integer> expectedGeneration, Function<Tx, R> body) {
        var handle = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        for (int attempt = 1; ; attempt++) {
            handle.savepoint(TRANSITION_SAVEPOINT);
            try {
                var tx = new Tx();
                tx.at = clock.instant();
                tx.inserted = insertHead && handle.createUpdate("INSERT INTO " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                                        " (type_name, workflow_id, generation) VALUES (:type, :id, 0) ON CONFLICT DO NOTHING")
                                                  .bind("type", type.toString())
                                                  .bind("id", id.toString())
                                                  .execute() == 1;
                tx.generation = readGeneration(type, id, true).orElse(-1);
                seams.reached(TransitionSeams.Point.HEAD_LOCKED);
                if (expectedGeneration.isPresent() && expectedGeneration.get() != tx.generation) {
                    log.debug("Ignoring a message for generation {} of {}/{}: the current generation is {}", expectedGeneration.get(), type, id, tx.generation);
                    tx.ignored = true;
                    tx.entries = List.of();
                } else {
                    tx.entries = tx.generation < 0 ? List.of() : historyStore.loadEntries(type, id);
                }
                tx.history = tx.entries.stream().map(EventLogHistoryStore.Entry::event).toList();
                tx.view = HistoryView.of(tx.history);
                seams.reached(TransitionSeams.Point.HISTORY_LOADED);
                var result = body.apply(tx);
                if (tx.result != null) {
                    seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
                    enqueueEffects(type, id, tx);
                    seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
                }
                handle.release(TRANSITION_SAVEPOINT);
                return result;
            } catch (ConcurrentHistoryAppendException e) {
                rollBack(handle);
                if (attempt >= maxTransitionAttempts) {
                    throw e;
                }
                log.debug("Transition of {}/{} lost its optimistic append (attempt {} of {}); retrying", type, id, attempt, maxTransitionAttempts);
            } catch (RuntimeException | Error e) {
                rollBack(handle);
                throw e;
            }
        }
    }

    private static void rollBack(org.jdbi.v3.core.Handle handle) {
        try {
            handle.rollbackToSavepoint(TRANSITION_SAVEPOINT);
        } catch (RuntimeException e) {
            log.debug("Rolling back to savepoint {} failed: {}", TRANSITION_SAVEPOINT, e.toString());
        }
    }

    private Optional<Integer> readGeneration(WorkflowName type, WorkflowId id, boolean lock) {
        return unitOfWorkFactory.getRequiredUnitOfWork().handle()
                                .createQuery("SELECT generation FROM " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                     " WHERE type_name = :type AND workflow_id = :id" + (lock ? " FOR UPDATE" : ""))
                                .bind("type", type.toString())
                                .bind("id", id.toString())
                                .mapTo(Integer.class)
                                .findOne();
    }

    private void enqueueEffects(WorkflowName type, WorkflowId id, Tx tx) {
        var order = tx.history.size();
        for (var event : tx.result.appended()) {
            switch (event) {
                case ActivityScheduled scheduled -> enqueue(type, id, order, new RunActivity(id, tx.generation, scheduled.step(), 1), Duration.ZERO);
                case TimerStarted timer -> enqueue(type, id, order, new FireTimer(id, tx.generation, timer.timer(), timer.dueAt()), delayUntil(timer.dueAt()));
                default -> {
                }
            }
            order++;
        }
    }

    /**
     * Queued as a plain {@link Message}, not an {@link OrderedMessage}: the queues deliver the messages of one ordered
     * key strictly in order, so a timer's delayed message (or a retry's) would hold every later message of its
     * instance until it is due, a cancelled timer's included. Correctness never depended on the order: the head-row
     * lock serialises an instance's transitions, and each message checks the history. The workflow id and the
     * history position travel as metadata ({@value #WORKFLOW_ID_METADATA_KEY}, {@value #HISTORY_ORDER_METADATA_KEY}),
     * for observability and dead-letter grouping.
     */
    private void enqueue(WorkflowName type, WorkflowId id, long order, Object message, Duration delay) {
        durableQueues.queueMessage(queueName(type),
                                   Message.of(message, MessageMetaData.of(WORKFLOW_ID_METADATA_KEY, id.toString(), HISTORY_ORDER_METADATA_KEY, String.valueOf(order))),
                                   delay);
    }

    private Duration delayUntil(Instant dueAt) {
        var delay = Duration.between(clock.instant(), dueAt);
        return delay.isNegative() ? Duration.ZERO : delay;
    }

    static Duration backoff(RetrySchedule retry, int failedAttempt) {
        var millis = retry.initialDelay().toMillis() * Math.pow(retry.multiplier(), failedAttempt - 1);
        var max = retry.maxDelay().toMillis();
        return Duration.ofMillis((long) Math.min(millis, max));
    }

    private WorkflowDefinition<?, ?> definitionOf(WorkflowName type, WorkflowId id, HistoryView view) {
        var recorded = view.type().orElseThrow(() -> new IllegalStateException("Workflow " + type + "/" + id + " has no WorkflowStarted"));
        return registry.definition(recorded)
                       .orElseThrow(() -> new IllegalStateException("Workflow " + type + "/" + id + " runs version " + recorded.version() +
                                                                    ", which is not registered in this deployment"));
    }

    private WorkflowType typeOf(Class<? extends WorkflowDefinition<?, ?>> definitionClass) {
        requireNonNull(definitionClass, "No definition provided");
        return registry.types().stream()
                       .filter(t -> registry.definition(t).map(d -> d.getClass() == definitionClass).orElse(false))
                       .findFirst()
                       .orElseThrow(() -> new IllegalArgumentException("Workflow definition " + definitionClass.getName() + " is not registered"));
    }

    /**
     * Joins the caller's unit of work as it is (a refused call neither wraps the exception nor marks the caller's unit
     * of work rollback-only: the transition's savepoint has already undone what it did), or runs in a new one.
     */
    private <R> R inUnitOfWork(java.util.function.Supplier<R> work) {
        if (unitOfWorkFactory.getCurrentUnitOfWork().isPresent()) {
            return work.get();
        }
        try {
            return unitOfWorkFactory.withUnitOfWork(uow -> work.get());
        } catch (UnitOfWorkException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }

    /** The state of one transition attempt */
    private static final class Tx {
        Instant                          at;
        boolean                          inserted;
        boolean                          ignored;
        int                              generation;
        List<EventLogHistoryStore.Entry> entries;
        List<HistoryEvent>               history;
        HistoryView                      view;
        TransitionResult<?>              result;

        void appended(TransitionResult<?> result) {
            this.result = result;
        }

        Optional<EventId> eventIdOf(HistoryEvent event) {
            return entries.stream().filter(e -> e.event() == event).map(EventLogHistoryStore.Entry::eventId).findFirst();
        }

        Optional<EventId> lastEntry(java.util.function.Predicate<HistoryEvent> match) {
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (match.test(entries.get(i).event())) {
                    return Optional.of(entries.get(i).eventId());
                }
            }
            return Optional.empty();
        }
    }

    private record TransactionalActivityContext(WorkflowType workflowType, WorkflowId workflowId, StepId stepId, int attempt) implements ActivityContext {
        @Override
        public String idempotencyKey() {
            return workflowId + ":" + stepId;
        }

        @Override
        public void heartbeat(Object checkpoint) {
            throw new UnsupportedOperationException("A transactional activity runs inside the transition's transaction and has no lease to renew");
        }

        @Override
        public <T> Optional<T> lastCheckpoint(Class<T> checkpointType) {
            return Optional.empty();
        }
    }

    /**
     * Builds an {@link EventLogDurableWorkflows}. Required: {@link #setRegistry}, {@link #setEventStore},
     * {@link #setDurableQueues}. The durable queues must use the event store's unit-of-work factory, so a queue
     * handler's acknowledgement and the transition commit together.
     */
    public static final class Builder {
        private WorkflowRegistry                                                registry;
        private ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore;
        private DurableQueues                                                   durableQueues;
        private Clock                                                           clock                 = Clock.systemUTC();
        private RedeliveryPolicy                                                redeliveryPolicy      = RedeliveryPolicy.exponentialBackoff(Duration.ofMillis(200), Duration.ofMillis(200), 2.0,
                                                                                                                         Duration.ofSeconds(30), 20);
        private int                                                             parallelConsumers     = 4;
        private int                                                             maxTransitionAttempts = 3;
        private SchemaOwnership                                                 schemaOwnership       = SchemaOwnership.COMPONENT;
        private DeterminismVerification                                         determinism           = DeterminismVerification.off();

        public Builder setRegistry(WorkflowRegistry registry) {
            this.registry = registry;
            return this;
        }

        /**
         * @param eventStore the {@code EventLogEventStore}; its unit-of-work factory is the one every transition runs in
         */
        public Builder setEventStore(ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore) {
            this.eventStore = eventStore;
            return this;
        }

        public Builder setDurableQueues(DurableQueues durableQueues) {
            this.durableQueues = durableQueues;
            return this;
        }

        /**
         * @param clock the clock of every transition's timestamp; {@code Clock.systemUTC()} by default
         */
        public Builder setClock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * @param redeliveryPolicy for engine-level failures only (database, serialization, a missing activity type or
         *                         definition version, a bug in a definition: G5, G23); an activity's own failures follow
         *                         its {@code RetrySchedule}
         */
        public Builder setRedeliveryPolicy(RedeliveryPolicy redeliveryPolicy) {
            this.redeliveryPolicy = redeliveryPolicy;
            return this;
        }

        public Builder setParallelConsumers(int parallelConsumers) {
            if (parallelConsumers < 1) {
                throw new IllegalArgumentException("parallelConsumers must be 1 or higher");
            }
            this.parallelConsumers = parallelConsumers;
            return this;
        }

        /**
         * @param maxTransitionAttempts how many times one call runs a transition that lost its optimistic append, 1 or
         *                              more; 3 by default
         */
        public Builder setMaxTransitionAttempts(int maxTransitionAttempts) {
            if (maxTransitionAttempts < 1) {
                throw new IllegalArgumentException("maxTransitionAttempts must be 1 or higher");
            }
            this.maxTransitionAttempts = maxTransitionAttempts;
            return this;
        }

        /**
         * @param schemaOwnership {@link SchemaOwnership#COMPONENT} (default) creates {@code wf_instance_heads} when the
         *                        engine is built; {@link SchemaOwnership#HARNESS} leaves it to the schema harness, with
         *                        {@link DurableWorkflowsSchemaContributor} registered there
         */
        public Builder setSchemaOwnership(SchemaOwnership schemaOwnership) {
            this.schemaOwnership = schemaOwnership;
            return this;
        }

        public Builder setDeterminismVerification(DeterminismVerification determinism) {
            this.determinism = determinism;
            return this;
        }

        public EventLogDurableWorkflows build() {
            return new EventLogDurableWorkflows(this);
        }
    }
}
