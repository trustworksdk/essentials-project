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

import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.json.JSONDeserializationException;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlCreateSchemaApplier;
import dk.trustworks.essentials.components.foundation.schema.SchemaOwnership;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.types.EventId;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.activity.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import org.slf4j.*;

import dk.trustworks.essentials.components.workflows.upgrade.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static dk.trustworks.essentials.shared.FailFast.*;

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
 * <b>External and asynchronous activities</b> (phase 4) run outside every transaction. A {@link RunActivity} of one
 * is a claim (G35): it records {@code ActivityStarted}, writes the step's {@code wf_activity_leases} row and queues
 * an {@link ActivityDeadline}; once the claim commits, the attempt runs on a virtual thread of the engine's executor
 * (G36), bounded by a global and a per-activity-type permit count. A heartbeat renews the lease and stores a checkpoint
 * (G38). The outcome is recorded by a transition of its own, fenced by attempt (G37): a result of an attempt that is no
 * longer current is recorded as ignored (from outside only once per attempt, G105). An attempt whose lease or start-to-close timeout runs out times out at its
 * deadline (G39). An {@link AsyncActivity}'s attempt ends with {@link #completeActivity} or {@link #failActivity}.
 * Every activity's failures follow its {@code RetrySchedule} ({@code ActivityAttemptFailed}, the next attempt queued
 * with the backoff as delivery delay). A rollback-only activity runs in a unit of work of its own that is always rolled
 * back, in which every event-store append is refused (G50); its result is recorded like a transactional activity's.
 * Every transition is checked against the {@link TransitionLimits} (G49).
 */
public final class EventLogDurableWorkflows implements DurableWorkflows, Lifecycle {
    private static final Logger log = LoggerFactory.getLogger(EventLogDurableWorkflows.class);

    /** Prefix of every workflow type's queue */
    public static final String QUEUE_NAME_PREFIX = "wf:";

    /** Metadata key of a queue message's workflow id */
    public static final String WORKFLOW_ID_METADATA_KEY   = "workflowId";
    /** Metadata key of a queue message's position: the size of the history after the entry that queued it */
    public static final String HISTORY_ORDER_METADATA_KEY = "historyOrder";
    /**
     * Metadata key of how many times a queue message has already waited for a deployment that registers its instance's
     * version (G153); absent until the first wait
     */
    public static final String VERSION_MISSING_WAITS_METADATA_KEY = "versionMissingWaits";
    /** Metadata key of the activity type a {@link RunActivity} found no free permit for (G35); absent until its first such wait */
    public static final String PERMIT_ACTIVITY_TYPE_METADATA_KEY  = "permitActivityType";
    /** Metadata key of how many times a {@link RunActivity} has been queued again for want of a permit (G35); absent until the first */
    public static final String PERMIT_WAITS_METADATA_KEY          = "permitWaits";

    /** The most dead letters of a workflow type's queue {@link #deadLetters} examines */
    static final int MAX_DEAD_LETTERS_EXAMINED = 500;

    /**
     * By history order, then by added timestamp: a dead-lettered transition leaves the history as it was, so messages queued
     * by repeated resumes share their history order. The shard-owned queues return no added timestamp for a dead letter
     */
    private static final Comparator<QueuedMessage> QUEUED_LATER = Comparator.comparingLong(EventLogDurableWorkflows::historyOrder)
                                                                            .thenComparing(QueuedMessage::getAddedTimestamp, Comparator.nullsFirst(Comparator.naturalOrder()));

    private static final String TRANSITION_SAVEPOINT = "wf_transition";
    private static final String ACTIVITY_SAVEPOINT   = "wf_activity";

    private final WorkflowRegistry                                       registry;
    private final EventLogHistoryStore                                   historyStore;
    private final EventStoreUnitOfWorkFactory<EventStoreUnitOfWork>      unitOfWorkFactory;
    private final DurableQueues                                          durableQueues;
    private final Clock                                                  clock;
    private final RedeliveryPolicy                                       redeliveryPolicy;
    private final int                                                    parallelConsumers;
    private final Map<WorkflowName, Integer>                             parallelConsumersPerType;
    private final int                                                    maxTransitionAttempts;
    private final TransitionLoop                                         loop;
    private final TransitionLimits                                       limits;
    /** Entries between two history snapshots; 0: no snapshots (phase 8) */
    private final int                                                    snapshotEvery;
    private final RollbackOnlyActivities                                 rollbackOnly;
    private final ActivityExecutor                                       executor;
    private final String                                                 workerId;
    private final Duration                                               backpressureDelay;
    private final Duration                                               shutdownGracePeriod;
    private final WorkflowInstancesView                                  instancesView;
    private final DurableWorkflowsQueries                                queries;
    private final ClaimCallback                                          claimCallback = new ClaimCallback();
    private final MetersCallback                                         metersCallback = new MetersCallback();
    private final WorkflowMetrics                                        metrics;
    private final Map<WorkflowName, DurableQueueConsumer>                consumers = new ConcurrentHashMap<>();
    private volatile TransitionSeams                                     seams     = TransitionSeams.NONE;
    private volatile boolean                                             started;
    private final boolean                                                allowMissingVersions;
    private final ActivityTokenSigner                                    tokenSigner;

    private EventLogDurableWorkflows(Builder builder) {
        this.registry = requireNonNull(builder.registry, "No registry provided");
        requireNonNull(builder.eventStore, "No eventStore provided");
        this.historyStore = new EventLogHistoryStore(builder.eventStore);
        this.unitOfWorkFactory = builder.eventStore.getUnitOfWorkFactory();
        this.durableQueues = requireNonNull(builder.durableQueues, "No durableQueues provided");
        this.clock = requireNonNull(builder.clock, "No clock provided");
        this.redeliveryPolicy = requireNonNull(builder.redeliveryPolicy, "No redeliveryPolicy provided");
        this.parallelConsumers = builder.parallelConsumers;
        this.parallelConsumersPerType = Map.copyOf(builder.parallelConsumersPerType);
        this.maxTransitionAttempts = builder.maxTransitionAttempts;
        this.executor = new ActivityExecutor(builder.maxConcurrentActivities);
        this.workerId = requireNonNull(builder.workerId, "No workerId provided");
        this.allowMissingVersions = builder.allowMissingVersions;
        this.tokenSigner = builder.activityTokenKeys == null ? ActivityTokenSigner.none()
                                                             : ActivityTokenSigner.of(builder.activityTokenKeys, builder.acceptUnsignedTokens);
        this.backpressureDelay = requireNonNull(builder.backpressureDelay, "No backpressureDelay provided");
        this.shutdownGracePeriod = requireNonNull(builder.shutdownGracePeriod, "No shutdownGracePeriod provided");
        this.limits = TransitionLimits.of(builder.maxScheduledPerTransition, builder.maxPayloadBytes, builder.maxHistoryEvents, EventLogDurableWorkflows::jsonSize);
        this.snapshotEvery = builder.snapshotEvery;
        this.loop = new TransitionLoop(historyStore, registry, RequestEquality.json(WorkflowJson.mapper()),
                                       requireNonNull(builder.determinism, "No determinism provided"), limits);
        this.rollbackOnly = new RollbackOnlyActivities(unitOfWorkFactory);
        builder.eventStore.addEventStoreInterceptor(rollbackOnly);
        if (requireNonNull(builder.schemaOwnership, "No schemaOwnership provided") == SchemaOwnership.COMPONENT) {
            PostgresqlCreateSchemaApplier.applyOwnSchema(unitOfWorkFactory, new DurableWorkflowsSchemaContributor());
        }
        this.queries = new DurableWorkflowsQueries(unitOfWorkFactory, registry);
        this.metrics = builder.meterRegistry == null
                       ? WorkflowMetrics.NONE
                       : new MicrometerWorkflowMeters(builder.meterRegistry, queries::countPerVersionAndStatus, registry::types,
                                                      requireNonNull(builder.instancesGaugeRefreshInterval, "No instancesGaugeRefreshInterval provided"));
        if (builder.instancesView) {
            var eventLog = builder.eventLog != null ? builder.eventLog
                                                    : builder.eventStore instanceof EventLogEventStore eventLogEventStore ? eventLogEventStore.eventLog() : null;
            if (eventLog == null) {
                throw new IllegalArgumentException("The workflow instances view needs the EventLog: call setEventLog(...) when the event store is not an " +
                                                   "EventLogEventStore, or setInstancesView(false)");
            }
            this.instancesView = new WorkflowInstancesView(eventLog, historyStore, unitOfWorkFactory, builder.pageTransactions);
        } else {
            this.instancesView = null;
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

    /**
     * @return the instances view this engine starts and stops; empty when disabled with
     * {@link Builder#setInstancesView(boolean)}
     */
    public Optional<WorkflowInstancesView> instancesView() {
        return Optional.ofNullable(instancesView);
    }

    /**
     * @return lists and counts of instances from the instances view; the view may be run by another instance of the
     * application (it is exclusive), so these work with this engine's view disabled too
     */
    public DurableWorkflowsQueries queries() {
        return queries;
    }

    // ------------------------------------------------------------------------------------------------ lifecycle

    /**
     * Starts the activity executor, registers every registered workflow type's {@code wf_<name>} aggregate type and
     * starts a consumer on its queue, then starts the instances view over those types unless it is disabled.
     */
    @Override
    public synchronized void start() {
        if (started) {
            return;
        }
        checkMissingVersions();
        checkParallelConsumersPerType();
        executor.start();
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
                                                                               .setParallelConsumers(parallelConsumersFor(name))
                                                                               .setQueueMessageHandler(message -> handle(name, message))
                                                                               .build()));
        }
        if (instancesView != null) {
            instancesView.start(registry.types().stream().map(WorkflowType::name).distinct().toList());
        }
        metrics.start();
        started = true;
        log.info("Started durable workflows for {}", consumers.keySet());
    }

    /**
     * @return the handlers of {@code wf:<name>}: the type's {@link Builder#setParallelConsumers(WorkflowName, int)}
     * override, else {@link Builder#setParallelConsumers(int)}
     */
    int parallelConsumersFor(WorkflowName name) {
        return parallelConsumersPerType.getOrDefault(name, parallelConsumers);
    }

    /** A per-type handler count for a type that is not registered is a typo: refused, so it never silently does nothing */
    private void checkParallelConsumersPerType() {
        var registered = registry.types().stream().map(WorkflowType::name).collect(java.util.stream.Collectors.toSet());
        var unknown = parallelConsumersPerType.keySet().stream().filter(n -> !registered.contains(n)).map(WorkflowName::toString).sorted().toList();
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("parallelConsumers is set for workflow types that are not registered: " + unknown + "; registered: " +
                                               registered.stream().map(WorkflowName::toString).sorted().toList());
        }
    }

    /**
     * The missing-version startup check (design *Versioning* point 2, G67, G75): running instances of a version this
     * engine has not registered are refused at startup, naming type, version and count, unless
     * {@link Builder#setAllowMissingVersions(boolean)} turns that into a warning. That includes a type no version of
     * which is registered (an orphaned type).
     * <p>
     * The instances are counted in the {@code wf_instances} table, so the check sees only what a
     * {@link WorkflowInstancesView} of some engine has written there. The view follows the history asynchronously: an
     * instance started just before a deployment may not be in it yet and is then missed. When no engine runs the view,
     * the table gets no new rows and the check can pass although instances run on a missing version. An engine whose own
     * view is off therefore logs a WARN, and still checks, because another engine may run the view (G65).
     */
    private void checkMissingVersions() {
        if (instancesView == null) {
            log.warn("The instances view is off in this engine (setInstancesView(false), essentials.workflows.instances-view.enabled=false): the check for running " +
                     "instances of versions this deployment does not register sees only what another engine's view has written; while no engine runs the view, newer instances are missed");
        }
        var missing = new java.util.LinkedHashMap<WorkflowType, Long>();
        queries.countRunningPerVersion().forEach((type, count) -> {
            if (registry.definition(type).isEmpty() && count > 0) {
                missing.put(type, count);
            }
        });
        if (missing.isEmpty()) {
            return;
        }
        var described = missing.entrySet().stream()
                               .map(e -> e.getKey().name() + " version " + e.getKey().version() + ": " + e.getValue() + " running instance" + (e.getValue() == 1 ? "" : "s"))
                               .collect(java.util.stream.Collectors.joining("; "));
        if (!allowMissingVersions) {
            throw new IllegalStateException("Durable workflows refuse to start: instances are running on versions this deployment does not register (" + described +
                                            "). Register those versions again, upgrade or finish the instances, or set allow-missing-versions to start anyway");
        }
        log.warn("Instances are running on versions this deployment does not register ({}); they are not transitioned until the version is registered " +
                 "again, and show as VERSION_MISSING", described);
    }

    /**
     * Stops the queue consumers, then gives running external and asynchronous attempts the shutdown grace period to
     * finish and record their results (G45); attempts still running after it are interrupted, their results are not
     * recorded, and each times out at its deadline.
     */
    @Override
    public synchronized void stop() {
        metrics.stop();
        if (instancesView != null) {
            instancesView.stop();
        }
        consumers.values().forEach(DurableQueueConsumer::cancel);
        consumers.clear();
        executor.stop(shutdownGracePeriod);
        started = false;
    }

    /** Test seam: false once {@link #stop()} has shut the activity executor down, during its grace period too */
    boolean isTakingActivities() {
        return executor.isRunning();
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    /** The size of a payload measured for {@code maxPayloadBytes}: its bytes serialized as JSON by {@link WorkflowJson} */
    private static int jsonSize(Object payload) {
        return WorkflowJson.mapper().writeValueAsBytes(payload).length;
    }

    // ------------------------------------------------------------------------------------------------ API

    @Override
    public WorkflowType start(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object input, StartOptions options) {
        requireNonNull(options, "No options provided");
        var latest = latestDefinition(definition);
        return startTransition(latest.type(), id, input, options);
    }

    @Override
    public WorkflowType start(WorkflowType type, WorkflowId id, Object input, StartOptions options) {
        requireNonNull(type, "No type provided");
        requireNonNull(options, "No options provided");
        registry.definition(type).orElseThrow(() -> new IllegalArgumentException("Workflow type " + type.name() + " version " + type.version() + " is not registered"));
        return startTransition(type, id, input, options);
    }

    /**
     * {@code start} is idempotent by id and input (decision G3): the head row is inserted, and when it already exists
     * the recorded input is compared as JSON (G4) with the given one, and a given business key with the recorded one.
     * After a {@code continueAsNew} the current generation's input and the original (generation 0) input are both
     * accepted (G101): a caller that retries its original {@code start} gets the type back, not a refusal. The type
     * returned for an existing instance carries the version it runs now, which an upgrade may have changed.
     */
    private WorkflowType startTransition(WorkflowType type, WorkflowId id, Object input, StartOptions options) {
        requireNonNull(id, "No id provided");
        var definition = registry.definition(type)
                                 .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type.name() + "' version " + type.version() +
                                                                                 " is not registered"));
        return inUnitOfWork(() -> transition(type.name(), id, true, Optional.empty(), tx -> {
            if (!tx.inserted) {
                var started = tx.view.size() == 0 ? null : (WorkflowStarted) tx.history.getFirst();
                if (started == null) {
                    throw new IllegalStateException("Workflow " + type.name() + "/" + id + " has a head row but no history");
                }
                var equality = RequestEquality.json(WorkflowJson.mapper());
                if (!equality.equal(started.input(), input) && !(tx.generation > 0 && equality.equal(originalInput(type.name(), id), input))) {
                    log.debug("Refusing to start {}/{}: generation {} is started with input {}, not {}", type.name(), id, tx.generation, started.input(), input);
                    throw new IllegalStateException(differentInput(type.name(), id, tx.generation, started.input(), input));
                }
                if (options.businessKey() != null && !options.businessKey().equals(started.businessKey())) {
                    throw new IllegalStateException("Workflow " + type.name() + "/" + id + " is already started with business key " +
                                                    started.businessKey() + ", not " + options.businessKey());
                }
                // not started.type(): an upgrade appends WorkflowUpgraded and leaves WorkflowStarted as it was
                return recordedType(tx.view, type.name(), id);
            }
            var result = tx.loop.transition(definition, id, new Fact.Started(input), tx.at, tx.history, options.businessKey());
            tx.appended(result);
            return type;
        }));
    }

    /**
     * Why a {@code start} with another input is refused. The message can reach logs, a queue message's delivery error
     * and the caller's own clients, so it names the two input types and never a value.
     *
     * @param recorded the input {@code generation}, the current one, was started with
     */
    static String differentInput(WorkflowName type, WorkflowId id, int generation, Object recorded, Object given) {
        var recordedType = UpgradeReplay.typeName(recorded);
        var givenType = UpgradeReplay.typeName(given);
        return "Workflow " + type + "/" + id + " is already started with a different input" +
               (generation > 0 ? " (neither its current generation " + generation + "'s input nor its original one): the current generation's input" : ": the recorded input") +
               (recordedType.equals(givenType)
                ? " and the given one are both of type " + recordedType + ", but their values differ"
                : " is of type " + recordedType + ", the given one of type " + givenType);
    }

    /**
     * @return generation 0's input, read only when a {@code start} after a continue did not match the current
     * generation's (G101)
     */
    private Object originalInput(WorkflowName type, WorkflowId id) {
        var original = historyStore.generation(0).load(type, id);
        return original.isEmpty() ? null : ((WorkflowStarted) original.getFirst()).input();
    }

    @Override
    public void signal(WorkflowName type, WorkflowId id, Object signal) {
        requireNonNull(signal, "No signal provided");
        factTransition(type, id, new Fact.SignalReceived(signal));
    }

    @Override
    public void signal(WorkflowName type, WorkflowId id, Object signal, String signalId) {
        requireNonNull(signal, "No signal provided");
        requireNonNull(signalId, "No signalId provided");
        factTransition(type, id, new Fact.SignalReceived(signal), FactDetails.ofSignal(signalId));
    }

    @Override
    public void signal(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id, Object signal, String signalId) {
        signal(typeOf(definition).name(), id, signal, signalId);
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
            tx.loop.terminate(type, id, reason, tx.at, tx.history);
            seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
            if (tx.view.hasClaimedAttempts()) {
                ActivityLeases.deleteInstance(unitOfWorkFactory.getRequiredUnitOfWork().handle(), type, id);
            }
            return null;
        }));
    }

    @Override
    public WorkflowType upgrade(WorkflowName type, WorkflowId id, int toVersion) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        var target = new WorkflowType(type, toVersion);
        var to = registry.definition(target)
                         .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type + "' version " + toVersion + " is not registered"));
        return inUnitOfWork(() -> transition(type, id, false, Optional.empty(), tx -> {
            requireExisting(type, id, tx);
            var from = recordedType(tx.view, type, id);
            var upgrade = registry.upgrade(from, toVersion)
                                  .orElseThrow(() -> new WorkflowUpgradeRefusedException("Upgrade of workflow " + type + "/" + id + " refused: no upgrade from version " +
                                                                                         from.version() + " to " + toVersion + " is registered", false));
            tx.appended(tx.loop.upgrade(to, upgrade, id, tx.at, tx.history));
            // no attempt runs (the upgrade refuses then), so a lease row left by a failed attempt only carries its
            // checkpoint: it follows a renamed step and goes with a dropped one
            ActivityLeases.carryOver(unitOfWorkFactory.getRequiredUnitOfWork().handle(), type, id, tx.generation, upgrade.stepIds());
            log.info("Upgraded workflow {}/{} from version {} to {}", type, id, from.version(), toVersion);
            return target;
        }));
    }

    @Override
    public UpgradeSummary upgradeAll(WorkflowType from, int toVersion, WorkflowId startAfter, int limit) {
        requireNonNull(from, "No from provided");
        requireTrue(limit >= 1, "limit must be 1 or higher");
        var target = new WorkflowType(from.name(), toVersion);
        registry.upgrade(from, toVersion)
                .orElseThrow(() -> new IllegalArgumentException("No upgrade of " + from.name() + " from version " + from.version() + " to " + toVersion + " is registered"));
        if (instancesView == null) {
            log.warn("The instances view is off in this engine (setInstancesView(false), essentials.workflows.instances-view.enabled=false): upgradeAll of {} from " +
                     "version {} to {} finds only the instances another engine's view has written, and misses newer ones while no engine runs the view", from.name(), from.version(), toVersion);
        }
        var range = upgradeRange(from, startAfter, limit);
        var outcomes = new UpgradeOutcomes();
        for (var id : range.ids()) {
            try {
                upgrade(from.name(), id, toVersion);
                outcomes.addUpgraded(id);
            } catch (WorkflowUpgradeRefusedException e) {
                // an instance refused only because an attempt is running is reported as retry later only (G76)
                if (e.retryLater()) {
                    outcomes.addRetryLater(id);
                } else {
                    outcomes.addRefused(id, e.getMessage());
                }
            } catch (ConcurrentHistoryAppendException e) {
                log.warn("Upgrading workflow {}/{} to version {} kept losing to concurrent appends; counted as retry later: {}", from.name(), id, toVersion, e.toString());
                outcomes.addRetryLater(id);
            } catch (IllegalArgumentException | IllegalStateException | JSONDeserializationException e) {
                // a broken limit, an instance that no longer exists, a history that cannot be read: the same again until something changes
                log.atWarn().setCause(e).log("Upgrading workflow {}/{} to version {} failed; counted as refused", from.name(), id, toVersion);
                outcomes.addRefused(id, e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (RuntimeException e) {
                // the instance's own unit of work is gone by now, so a current one is the caller's: every instance shares its
                // transaction, and the failure is the caller's to handle
                if (unitOfWorkFactory.getCurrentUnitOfWork().isPresent()) {
                    throw e;
                }
                log.warn("Upgrading workflow {}/{} to version {} failed; counted as retry later", from.name(), id, toVersion, e);
                outcomes.addRetryLater(id);
            }
        }
        log.info("Upgraded {} instance(s) of {} from version {} to {}; {} refused, {} to retry later; {}", outcomes.upgradedCount, from.name(), from.version(), toVersion,
                 outcomes.refusedCount, outcomes.retryLaterCount, range.continueAfter() == null ? "no more instances listed" : "more instances listed after " + range.continueAfter());
        return new UpgradeSummary(from, target, outcomes.upgradedCount, outcomes.refusedCount, outcomes.retryLaterCount,
                                  outcomes.upgraded, outcomes.refused, outcomes.retryLater, range.continueAfter());
    }

    /**
     * The instances one call of {@link #upgradeAll} or {@link #checkUpgradeAll} examines
     *
     * @param continueAfter the last of {@code ids} when the view lists more after it, else null
     */
    private record UpgradeRange(List<WorkflowId> ids, WorkflowId continueAfter) {
        private UpgradeRange {
            ids = List.copyOf(ids);
        }
    }

    private UpgradeRange upgradeRange(WorkflowType from, WorkflowId startAfter, int limit) {
        // one id more than asked for tells whether any is left
        var ids = queries.notStoppedIds(from, startAfter, limit + 1L);
        return ids.size() > limit ? new UpgradeRange(ids.subList(0, limit), ids.get(limit - 1)) : new UpgradeRange(ids, null);
    }

    /** Counts every outcome of an {@link UpgradeRange} and keeps the first {@link UpgradeSummary#MAX_LISTED_IDS} ids of each */
    private static final class UpgradeOutcomes {
        private int                           upgradedCount;
        private int                           refusedCount;
        private int                           retryLaterCount;
        private final List<WorkflowId>        upgraded   = new ArrayList<>();
        private final Map<WorkflowId, String> refused    = new LinkedHashMap<>();
        private final Set<WorkflowId>         retryLater = new HashSet<>();

        void addUpgraded(WorkflowId id) {
            upgradedCount++;
            if (upgradedCount <= UpgradeSummary.MAX_LISTED_IDS) {
                upgraded.add(id);
            }
        }

        void addRefused(WorkflowId id, String reason) {
            refusedCount++;
            if (refusedCount <= UpgradeSummary.MAX_LISTED_IDS) {
                refused.put(id, reason);
            }
        }

        void addRetryLater(WorkflowId id) {
            retryLaterCount++;
            if (retryLaterCount <= UpgradeSummary.MAX_LISTED_IDS) {
                retryLater.add(id);
            }
        }
    }

    @Override
    public UpgradeCheck checkUpgradeAll(WorkflowType from, int toVersion, WorkflowId startAfter, int limit) {
        requireNonNull(from, "No from provided");
        requireTrue(limit >= 1, "limit must be 1 or higher");
        var target = new WorkflowType(from.name(), toVersion);
        var to = registry.definition(target)
                         .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + from.name() + "' version " + toVersion + " is not registered"));
        var upgrade = registry.upgrade(from, toVersion)
                              .orElseThrow(() -> new IllegalArgumentException("No upgrade of " + from.name() + " from version " + from.version() + " to " + toVersion + " is registered"));
        var range = upgradeRange(from, startAfter, limit);
        var outcomes = new UpgradeOutcomes();
        for (var id : range.ids()) {
            var loaded = loadForShadow(from.name(), id);
            if (loaded.isEmpty() || loaded.get().history().isEmpty()) {
                outcomes.addRefused(id, "Workflow " + from.name() + "/" + id + " no longer exists or has no history");
                continue;
            }
            // the preview refuses an instance that has moved to another version since the view listed it, as upgrade does
            var outcome = UpgradePreview.apply(to, upgrade, id, loaded.get().generation(), loaded.get().history());
            if (outcome.refusal().isEmpty()) {
                outcomes.addUpgraded(id);
            } else if (outcome.refusal().get().retryLater()) {
                outcomes.addRetryLater(id);
            } else {
                outcomes.addRefused(id, outcome.refusal().get().getMessage());
            }
        }
        log.debug("Checked the upgrade of {} instance(s) of {} from version {} to {}: {} would upgrade, {} would be refused, {} to retry later",
                  range.ids().size(), from.name(), from.version(), toVersion, outcomes.upgradedCount, outcomes.refusedCount, outcomes.retryLaterCount);
        return new UpgradeCheck(from, target, outcomes.upgradedCount, outcomes.refusedCount, outcomes.retryLaterCount,
                                outcomes.upgraded, outcomes.refused, outcomes.retryLater, range.continueAfter());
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
            return HistoryView.of(historyStore.generation(generation.get()).load(type, id)).toStatus(id, generation.get());
        });
    }

    @Override
    public Optional<WorkflowStatus> status(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id) {
        return status(typeOf(definition).name(), id);
    }

    @Override
    public boolean resume(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return inUnitOfWork(() -> {
            var generation = readGeneration(type, id, false);
            if (generation.isEmpty()) {
                return false;
            }
            enqueue(type, id, historyStore.generation(generation.get()).load(type, id).size(), new Resume(id, generation.get()), Duration.ZERO);
            log.info("Queued a resume of workflow {}/{} (generation {})", type, id, generation.get());
            return true;
        });
    }

    @Override
    public List<HistoryEvent> history(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return inUnitOfWork(() -> readGeneration(type, id, false).map(generation -> historyStore.generation(generation).load(type, id))
                                                                  .orElse(List.of()));
    }

    @Override
    public Optional<WorkflowInstanceHistory> instanceHistory(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        return inUnitOfWork(() -> readGeneration(type, id, false).flatMap(generation -> {
            var history = historyStore.generation(generation).load(type, id);
            return HistoryView.of(history).toStatus(id, generation).map(status -> new WorkflowInstanceHistory(status, history));
        }));
    }

    @Override
    public int purgeStopped(WorkflowName type, Duration stoppedFor, int maxInstances) {
        requireNonNull(type, "No type provided");
        requireNonNull(stoppedFor, "No stoppedFor provided");
        requireTrue(!stoppedFor.isNegative(), "stoppedFor must not be negative");
        requireTrue(maxInstances >= 1, "maxInstances must be 1 or higher");
        var stoppedBefore = clock.instant().minus(stoppedFor);
        return inUnitOfWork(() -> {
            var purged = StoppedInstancePurge.purge(unitOfWorkFactory.getRequiredUnitOfWork().handle(), type, stoppedBefore, maxInstances);
            log.debug("Purged {} stopped instance(s) of {} with no history entry after {} (at most {})", purged, type, stoppedBefore, maxInstances);
            return purged;
        });
    }

    /**
     * {@inheritDoc}
     * <p>
     * Examines up to {@value #MAX_DEAD_LETTERS_EXAMINED} dead letters in one page, those the queue returns first. Pages are
     * read by position, so further pages could repeat or skip some when dead letters come or go between two reads. The queue is read after the generation, in no
     * unit of work of this engine unless the caller has one: the shard-owned queues read on a connection of their own.
     */
    @Override
    public WorkflowDeadLetters deadLetters(WorkflowName type, WorkflowId id) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        var generation = inUnitOfWork(() -> readGeneration(type, id, false));
        if (generation.isEmpty()) {
            return new WorkflowDeadLetters(0, null, false);
        }
        // one more than is examined, to tell whether the queue holds more
        return deadLettersOf(id, generation.get(),
                             durableQueues.getDeadLetterMessages(queueName(type), DurableQueues.QueueingSortOrder.ASC, 0, MAX_DEAD_LETTERS_EXAMINED + 1L));
    }

    static WorkflowDeadLetters deadLettersOf(WorkflowId id, int generation, List<QueuedMessage> page) {
        var ofInstance = page.stream()
                             .limit(MAX_DEAD_LETTERS_EXAMINED)
                             .filter(message -> addresses(message.getPayload(), id, generation))
                             .toList();
        // on a full tie the later one of the page: the shard-owned queues return dead letters in the order they were dead-lettered
        var latest = ofInstance.stream().reduce((a, b) -> QUEUED_LATER.compare(b, a) >= 0 ? b : a);
        return new WorkflowDeadLetters(ofInstance.size(), latest.map(QueuedMessage::getLastDeliveryError).orElse(null), page.size() > MAX_DEAD_LETTERS_EXAMINED);
    }

    private static boolean addresses(Object payload, WorkflowId id, int generation) {
        return switch (payload) {
            case RunActivity run -> run.generation() == generation && run.workflowId().equals(id);
            case FireTimer fire -> fire.generation() == generation && fire.workflowId().equals(id);
            case ActivityDeadline deadline -> deadline.generation() == generation && deadline.workflowId().equals(id);
            case Resume resume -> resume.generation() == generation && resume.workflowId().equals(id);
            case null, default -> false;
        };
    }

    /**
     * Records the result of the asynchronous activity attempt {@code token} names (G41, G105), in the caller's unit of
     * work or a new one. A result for an attempt that is not the current, claimed one, for a closed step or a stopped
     * instance, or for an older generation of the instance (one that continued as new) is recorded as ignored, once per
     * step and attempt: a further one, whether a result or a failure, is only logged and the call returns normally.
     *
     * @throws IllegalStateException          when the instance does not exist, or the step's activity is not an
     *                                        {@code AsyncActivity} (G44)
     * @throws IllegalArgumentException       when the token names a generation the instance has not reached
     * @throws WorkflowLimitExceededException when {@code result} is above {@code maxPayloadBytes} (G49); nothing is
     *                                        recorded
     */
    @Override
    public void completeActivity(ActivityToken token, Object result) {
        requireNonNull(token, "No token provided");
        tokenSigner.verify(token);
        limits.checkPayload("result of step '" + token.stepId() + "'", token.workflowType(), token.workflowId(), result);
        settleFromOutside(token, view -> new Outcome(new Fact.ActivityCompleted(token.stepId(), result), false, true));
    }

    /**
     * Records the failure of the asynchronous activity attempt {@code token} names (G41, G105), fenced like
     * {@link #completeActivity}. It follows the step's retry schedule; a failure whose exception type is one of the
     * schedule's non-retryable types (or a loadable subclass of one) fails the step at once. A message above
     * {@value TransitionLimits#MAX_FAILURE_MESSAGE_LENGTH} characters, or an exception type above
     * {@value TransitionLimits#MAX_FAILURE_TYPE_LENGTH}, is not refused but recorded cut to at most that length (G49).
     *
     * @throws IllegalStateException    when the instance does not exist, or the step's activity is not an
     *                                  {@code AsyncActivity} (G44)
     * @throws IllegalArgumentException when the token names a generation the instance has not reached
     */
    @Override
    public void failActivity(ActivityToken token, Failure failure) {
        requireNonNull(token, "No token provided");
        requireNonNull(failure, "No failure provided");
        tokenSigner.verify(token);
        var step = token.stepId();
        settleFromOutside(token, view -> Outcome.failed(step, failure,
                                                        view.scheduled(step).map(s -> ActivityAttempts.isNonRetryable(s.options().retry(), failure))
                                                            .orElse(false), true));
    }

    private void settleFromOutside(ActivityToken token, Function<HistoryView, Outcome> outcome) {
        var type = token.workflowType();
        var id = token.workflowId();
        var step = token.stepId();
        inUnitOfWork(() -> transition(type, id, false, Optional.empty(), tx -> {
            requireExisting(type, id, tx);
            if (token.generation() > tx.generation) {
                throw new IllegalArgumentException("The activity token names generation " + token.generation() + " of workflow " + type + "/" + id +
                                                   ", which it has not reached; its current generation is " + tx.generation);
            }
            if (token.generation() < tx.generation) {
                ignoreForClosedGeneration(token, tx, outcome);
                return null;
            }
            requireAsyncActivity(type, id, tx.view, step);
            settle(type, id, tx, step, token.attempt(), outcome.apply(tx.view), null);
            return null;
        }));
    }

    /**
     * Decision G105: a result for a generation that has continued as new is recorded as {@link FactIgnored} in that
     * generation's own history (under the head row lock, so it cannot race the generation's other appends), never
     * applied to the current generation, which may have scheduled the same step id and attempt again. When the closed
     * generation's history is at {@code maxHistoryEvents} (it may have continued at the limit, G104) the result is only
     * logged, so a late webhook never fails on a limit of a generation that is over. So is an answer to an attempt that
     * already has an ignored one there.
     */
    private void ignoreForClosedGeneration(ActivityToken token, Tx tx, Function<HistoryView, Outcome> outcome) {
        var type = token.workflowType();
        var id = token.workflowId();
        var store = historyStore.generation(token.generation());
        var history = store.load(type, id);
        var view = HistoryView.of(history);
        requireAsyncActivity(type, id, view, token.stepId());
        var reason = ActivityAttempts.staleGeneration(token, tx.generation).orElseThrow();
        tx.outcome = MicrometerWorkflowMeters.TRANSITION_IGNORED;
        if (view.hasIgnoredAnswer(token.stepId(), token.attempt())) {
            logRepeatedAnswer(type, id, token.stepId(), token.attempt());
            return;
        }
        if (history.size() >= limits.maxHistoryEvents()) {
            log.debug("Ignoring the outcome of {}/{} step '{}' without recording it (generation {} is at maxHistoryEvents): {}", type, id, token.stepId(),
                      token.generation(), reason);
            return;
        }
        log.debug("Ignoring the outcome of {}/{} step '{}': {}", type, id, token.stepId(), reason);
        store.append(type, id, history.size(), List.of(new FactIgnored(outcome.apply(view).fact(), reason, tx.at, token.attempt())));
        seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
    }

    private static void logRepeatedAnswer(WorkflowName type, WorkflowId id, StepId step, int attempt) {
        log.debug("Ignoring an answer to attempt {} of {}/{} step '{}' without recording it: the history already holds an ignored answer to that attempt", attempt,
                  type, id, step);
    }

    /**
     * Decision G44: only an {@link AsyncActivity}'s result arrives from outside; the engine records the result of every
     * other activity itself.
     */
    private void requireAsyncActivity(WorkflowName type, WorkflowId id, HistoryView view, StepId step) {
        view.scheduled(step).ifPresent(scheduled -> registry.activity(scheduled.activityType()).ifPresent(activity -> {
            if (!(activity.activity() instanceof AsyncActivity<?>)) {
                throw new IllegalStateException("Step '" + step + "' of workflow " + type + "/" + id + " runs activity type '" + scheduled.activityType() +
                                                "', which is not an " + AsyncActivity.class.getSimpleName() +
                                                "; only an asynchronous activity's result is recorded by completeActivity/failActivity");
            }
        }));
    }

    @Override
    public ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition) {
        return ShadowRun.of(latestDefinition(definition));
    }

    @Override
    public ShadowRun shadow(WorkflowName type, WorkflowId id) {
        return liveShadow(type, id, recorded -> registry.definition(recorded)
                                                        .orElseThrow(() -> new IllegalArgumentException("Workflow " + type + "/" + id + " runs version " + recorded.version() +
                                                                                                        ", which is not registered in this deployment")));
    }

    @Override
    public ShadowRun shadow(WorkflowName type, WorkflowId id, int version) {
        requireNonNull(type, "No type provided");
        var chosen = WorkflowType.of(type.toString(), version);
        var definition = registry.definition(chosen)
                                 .orElseThrow(() -> new IllegalArgumentException("Workflow type " + type + " version " + version + " is not registered"));
        return liveShadow(type, id, recorded -> definition);
    }

    @Override
    public ShadowRun shadow(Class<? extends WorkflowDefinition<?, ?>> definition, WorkflowId id) {
        var chosen = typeOf(definition);
        return shadow(chosen.name(), id, chosen.version());
    }

    @Override
    public ShadowRun shadow(WorkflowDefinition<?, ?> definition, WorkflowId id) {
        requireNonNull(definition, "No definition provided");
        var type = requireNonNull(definition.type(), "Definition " + definition.getClass().getName() + " returned no type");
        return liveShadow(type.name(), id, recorded -> definition);
    }

    @Override
    public ShadowRun shadowUpgrade(WorkflowName type, WorkflowId id, int toVersion) {
        requireNonNull(type, "No type provided");
        var target = new WorkflowType(type, toVersion);
        var to = registry.definition(target)
                         .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type + "' version " + toVersion + " is not registered"));
        var upgrade = new WorkflowUpgrade[1];
        var run = liveShadow(type, id, recorded -> {
            upgrade[0] = registry.upgrade(recorded, toVersion)
                                 .orElseThrow(() -> new IllegalArgumentException("Workflow " + type + "/" + id + " runs version " + recorded.version() +
                                                                                 "; no upgrade from it to version " + toVersion + " is registered"));
            return to;
        });
        return run.upgrade(upgrade[0]);
    }

    /** A generation's history as stored, read for a shadow run or an upgrade check */
    private record Loaded(int generation, List<HistoryEvent> history) {
    }

    /**
     * The head generation's history, read without a lock in a read-only unit of work; empty when the instance does not
     * exist. A continue that commits between reading the head row and the stream is followed to the next generation.
     */
    private Optional<Loaded> loadForShadow(WorkflowName type, WorkflowId id) {
        return inUnitOfWork(() -> {
            for (int read = 0; read < 3; read++) {
                var generation = readGeneration(type, id, false);
                if (generation.isEmpty()) {
                    return Optional.<Loaded>empty();
                }
                var history = historyStore.generation(generation.get()).load(type, id);
                if (history.isEmpty() || !(history.getLast() instanceof HistoryEvent.WorkflowContinuedAsNew)) {
                    return Optional.of(new Loaded(generation.get(), history));
                }
            }
            throw new IllegalStateException("Workflow " + type + "/" + id + " kept continuing as new while its history was read for a shadow run; try again");
        });
    }

    /**
     * Phase 8: reads the current generation's history in a read-only unit of work (the caller's, or a new one that
     * writes nothing): no head-row lock, nothing appended, enqueued or snapshotted. A continue that commits between
     * reading the head row and reading the stream leaves the read generation ending in {@code WorkflowContinuedAsNew};
     * the read is then repeated for the next generation.
     */
    private ShadowRun liveShadow(WorkflowName type, WorkflowId id, java.util.function.Function<WorkflowType, WorkflowDefinition<?, ?>> choose) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        var loaded = loadForShadow(type, id)
                .orElseThrow(() -> new IllegalArgumentException("Workflow " + type + "/" + id + " does not exist; there is nothing to shadow"));
        var where = "Workflow " + type + "/" + id + " (generation " + loaded.generation() + ")";
        if (loaded.history().isEmpty()) {
            throw new IllegalArgumentException(where + " has no history; there is nothing to shadow");
        }
        var view = HistoryView.of(loaded.history());
        var definition = choose.apply(recordedType(view, type, id));
        if (!definition.type().name().equals(type)) {
            throw new IllegalArgumentException("Definition " + definition.getClass().getName() + " is of workflow type " + definition.type().name() +
                                               ", not " + type);
        }
        return ShadowRun.fromHistory(definition, id, loaded.generation(), loaded.history());
    }

    // ------------------------------------------------------------------------------------------------ queue

    private void handle(WorkflowName name, QueuedMessage message) {
        var payload = message.getMessage().getPayload();
        var order = historyOrder(message);
        inUnitOfWork(() -> {
            try {
                switch (payload) {
                    case RunActivity run -> runActivity(name, run, order, message);
                    case FireTimer fire -> fireTimer(name, fire, order);
                    case ActivityDeadline deadline -> activityDeadline(name, deadline, order);
                    case Resume resume -> resume(name, resume);
                    default -> throw new IllegalStateException("Queue " + queueName(name) + " carries a message of type " +
                                                               payload.getClass().getName() + ", which is not a workflow message");
                }
            } catch (VersionMissingException e) {
                waitForVersion(name, message, e);
            }
            requireCanCommit(name, payload);
            return null;
        });
    }

    /**
     * The commit of a unit of work marked rollback-only rolls back without throwing, and the queue would then delete the
     * message of a transition that left nothing behind. So the delivery fails instead, and the queue's
     * {@link RedeliveryPolicy} redelivers the message. A transactional activity that throws does not end here, as the
     * rollback to its savepoint takes its mark back; one that catches the failure of a nested unit of work and returns does.
     */
    private void requireCanCommit(WorkflowName name, Object payload) {
        var unitOfWork = unitOfWorkFactory.getRequiredUnitOfWork();
        if (unitOfWork.status() != UnitOfWorkStatus.MarkedForRollbackOnly) {
            return;
        }
        var cause = unitOfWork.getCauseOfRollback();
        var failure = new IllegalStateException("The unit of work handling " + payload.getClass().getSimpleName() + " of workflow type '" + name +
                                                        "' is marked rollback-only, so the transition cannot commit" +
                                                        (cause == null ? "" : "; it was marked because of: " + cause));
        if (cause != null) {
            // Not the cause: the queue looks through the cause chain, and would dead-letter an IllegalArgumentException at once
            failure.addSuppressed(cause);
        }
        throw failure;
    }

    /**
     * G153: the message's instance runs a version this deployment does not register (allow-missing-versions). It is
     * not a failure: in the handler's unit of work an identical copy (same payload and metadata, the history order
     * included) is queued with a delay from the {@link RedeliveryPolicy}'s schedule, capped by its maximum delay, and
     * the delivery returns normally, so the queue acknowledges it. The wait therefore never uses up the policy's
     * redeliveries and never dead-letters, on both queue engines; the count of waits travels in
     * {@value #VERSION_MISSING_WAITS_METADATA_KEY} so the delay grows. The transition already rolled back to its
     * savepoint, so nothing else is written. A duplicate copy (an acknowledgement lost after the commit) is harmless:
     * every message checks the history.
     */
    private void waitForVersion(WorkflowName name, QueuedMessage message, VersionMissingException e) {
        var original = message.getMessage();
        var metaData = original.getMetaData() == null ? new MessageMetaData() : new MessageMetaData(original.getMetaData());
        var waits = waits(metaData, VERSION_MISSING_WAITS_METADATA_KEY);
        var delay = redeliveryPolicy.calculateNextRedeliveryDelay(waits);
        metaData.put(VERSION_MISSING_WAITS_METADATA_KEY, String.valueOf(waits + 1));
        if (waits == 0) {
            log.info("{}; the message waits for a deployment that registers it", e.getMessage());
        } else {
            log.debug("{}; the message waits for a deployment that registers it (wait {}, next in {})", e.getMessage(), waits + 1, delay);
        }
        durableQueues.queueMessage(queueName(name), Message.of(original.getPayload(), metaData), delay);
    }

    static int waits(Map<String, String> metaData, String key) {
        var waits = metaData.get(key);
        if (waits == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(waits));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long historyOrder(QueuedMessage message) {
        var metaData = message.getMessage().getMetaData();
        var order = metaData == null ? null : metaData.get(HISTORY_ORDER_METADATA_KEY);
        if (order == null) {
            return 0;
        }
        try {
            return Long.parseLong(order);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * A queued step id read through the upgrades recorded since the message was queued (phase 7); null, after a DEBUG
     * log and with the transition counted as ignored, when an upgrade dropped the step
     */
    private StepId mappedStep(WorkflowName name, Tx tx, long order, StepId step, Object message) {
        var mapped = UpgradedHistory.mapStep(tx.history, order, step);
        if (mapped.isEmpty()) {
            log.debug("Ignoring {} of {}: an upgrade dropped step '{}'", message, name, step);
            tx.ignored = true;
            return null;
        }
        return mapped.get();
    }

    /**
     * A transactional activity runs inside this transition; an external or asynchronous one is claimed (G35), and the
     * claim hands the attempt to the executor once it has committed. {@link ClaimCallback} gives a registered claim's
     * permits back on a rollback; a transition that fails after its body made the claim never registers it, so its
     * permits are given back here. A message still waiting for a permit is queued again before any of that, except when
     * {@link PermitWait#needsTransition()} is true.
     */
    private void runActivity(WorkflowName name, RunActivity queued, long order, QueuedMessage message) {
        var wait = PermitWait.of(message.getMessage().getMetaData());
        if (wait.isPresent() && !wait.get().needsTransition() && !hasFreePermit(wait.get().activityType())) {
            waitForPermit(name, message, wait.get().next());
            return;
        }
        // The claim is not registered inside the transition's body: the rollback to the savepoint would drop it again
        var claimed = new AtomicReference<Claim>();
        try {
            claimOrRun(name, queued, order, wait.map(PermitWait::waits).orElse(0), claimed);
        } catch (RuntimeException | Error e) {
            var claim = claimed.get();
            if (claim != null) {
                claim.permit().release();
            }
            throw e;
        }
    }

    /**
     * Only a hint, as nothing is taken: the claim takes the permit. True for an activity type that needs none here
     * (transactional, or not registered), which the transition handles.
     */
    private boolean hasFreePermit(String activityType) {
        var needsPermit = registry.activity(activityType).filter(a -> !a.annotation().transactional()).isPresent();
        return !needsPermit || executor.hasFreePermit(activityType);
    }

    /**
     * Queues a copy of a {@link RunActivity} that still finds no free permit: same payload and metadata (the history
     * order included), with the wait counted. Nothing is locked or loaded.
     */
    private void waitForPermit(WorkflowName name, QueuedMessage message, PermitWait wait) {
        var original = message.getMessage();
        var delay = wait.delay(backpressureDelay);
        log.debug("Still no permit for {} of {} (activity type '{}', wait {}); queued again in {}", original.getPayload(), name, wait.activityType(), wait.waits(), delay);
        durableQueues.queueMessage(queueName(name), Message.of(original.getPayload(), new MessageMetaData(wait.addedTo(original.getMetaData()))), delay);
    }

    /**
     * @param permitWaits how many times the message has already waited for a permit
     * @param claimed set to the claim as soon as the transition's body has made it; left empty when it makes none
     */
    private void claimOrRun(WorkflowName name, RunActivity queued, long order, int permitWaits, AtomicReference<Claim> claimed) {
        var claim = transition(name, queued.workflowId(), false, Optional.of(queued.generation()), tx -> {
            if (tx.ignored) {
                return null;
            }
            var step = mappedStep(name, tx, order, queued.stepId(), queued);
            if (step == null) {
                return null;
            }
            var run = step.equals(queued.stepId()) ? queued : new RunActivity(queued.workflowId(), queued.generation(), step, queued.attempt());
            var view = tx.view;
            if (view.isStopped() || !view.isOpen(run.stepId()) || view.currentAttempt(run.stepId()) != run.attempt()) {
                log.debug("Ignoring {} of {}: the step is no longer open at this attempt", run, name);
                return null;
            }
            if (view.started(run.stepId()).filter(s -> s.attempt() == run.attempt()).isPresent()) {
                log.debug("Ignoring {} of {}: the attempt is already claimed", run, name);
                return null;
            }
            var scheduled = scheduledStep(view, name, run.workflowId(), run.stepId());
            // G5: an activity type that is not registered is an engine-level failure, left to the queue's RedeliveryPolicy
            var activity = registry.activity(scheduled.activityType())
                                   .orElseThrow(() -> new IllegalStateException("Workflow " + name + "/" + run.workflowId() + " step '" + run.stepId() +
                                                                                "' needs activity type '" + scheduled.activityType() +
                                                                                "', which is not registered in this deployment"));
            if (!activity.annotation().transactional()) {
                claimed.set(claim(name, run, tx, scheduled, activity, permitWaits));
                return claimed.get();
            }
            if (activity.annotation().rollbackOnly()) {
                runRollbackOnly(name, run, tx, scheduled, activity);
            } else {
                runTransactional(name, run, tx, scheduled, activity);
            }
            return null;
        });
        if (claim != null) {
            unitOfWorkFactory.getRequiredUnitOfWork().registerLifecycleCallbackForResource(claim, claimCallback);
        }
    }

    private void runTransactional(WorkflowName name, RunActivity run, Tx tx, ActivityScheduled scheduled, RegisteredActivity activity) {
        var view = tx.view;
        var definition = definitionOf(name, run.workflowId(), view);
        CausationContext.where(tx.eventIdOf(scheduled)).run(() -> {
            // The unit of work's savepoint, not the handle's: a rollback to it must also take back the events the activity
            // appended and the aggregates it registered, or the transition's commit would publish and persist them
            var unitOfWork = unitOfWorkFactory.getRequiredUnitOfWork();
            Object result = null;
            Exception failure = null;
            unitOfWork.savepoint(ACTIVITY_SAVEPOINT);
            try {
                @SuppressWarnings("unchecked")
                var executable = (Activity<Object, Object>) activity.activity();
                result = executable.execute(scheduled.request(), new TransactionalActivityContext(recordedType(view, name, run.workflowId()), run.workflowId(),
                                                                                                   tx.generation, run.stepId(), run.attempt(),
                                                                                                   tx.idempotencyKey(name, run.workflowId(), run.stepId()), tokenSigner));
                // G49: inside the savepoint, so an oversized result rolls the activity's writes back
                limits.checkPayload("result of step '" + run.stepId() + "'", name, run.workflowId(), result);
                // Not released here (phase 11, Q2.1: one round trip less): the transition's own release of
                // TRANSITION_SAVEPOINT also releases this nested one, and its rollback rolls this one back. A failure
                // above still rolls back to it alone (G49).
            } catch (Exception e) {
                // A savepoint is forgotten once rolled back to; PostgreSQL drops it at commit
                unitOfWork.rollbackToSavepoint(ACTIVITY_SAVEPOINT);
                failure = e;
            }
            seams.reached(TransitionSeams.Point.ACTIVITY_EXECUTED);
            if (failure == null) {
                tx.appended(tx.loop.transition(definition, run.workflowId(), new Fact.ActivityCompleted(run.stepId(), result), tx.at, tx.history));
                tx.attempt(name, scheduled, MicrometerWorkflowMeters.ATTEMPT_COMPLETED);
                return;
            }
            log.debug("Step '{}' of {}/{} failed at attempt {}: {}", run.stepId(), name, run.workflowId(), run.attempt(), failure.toString());
            recordAttemptFailure(name, run.workflowId(), tx, definition, scheduled, run.attempt(), Failure.of(failure),
                                 ActivityAttempts.isNonRetryable(scheduled.options().retry(), failure), null, null, false);
        });
    }

    /**
     * G50: the activity runs in a unit of work of its own that is always rolled back (see {@link RollbackOnlyActivities});
     * its result or failure is then recorded in this transition like a transactional activity's.
     */
    private void runRollbackOnly(WorkflowName name, RunActivity run, Tx tx, ActivityScheduled scheduled, RegisteredActivity activity) {
        var view = tx.view;
        var definition = definitionOf(name, run.workflowId(), view);
        var context = new TransactionalActivityContext(recordedType(view, name, run.workflowId()), run.workflowId(), tx.generation, run.stepId(), run.attempt(),
                                                       tx.idempotencyKey(name, run.workflowId(), run.stepId()), tokenSigner);
        @SuppressWarnings("unchecked")
        var executable = (Activity<Object, Object>) activity.activity();
        var outcome = rollbackOnly.run(activity.activityType(), tx.eventIdOf(scheduled), () -> executable.execute(scheduled.request(), context));
        Exception failure = outcome.failure();
        if (failure == null) {
            try {
                limits.checkPayload("result of step '" + run.stepId() + "'", name, run.workflowId(), outcome.result());
            } catch (WorkflowLimitExceededException e) {
                failure = e;
            }
        }
        seams.reached(TransitionSeams.Point.ACTIVITY_EXECUTED);
        var recordedFailure = failure;
        CausationContext.where(tx.eventIdOf(scheduled)).run(() -> {
            if (recordedFailure == null) {
                tx.appended(tx.loop.transition(definition, run.workflowId(), new Fact.ActivityCompleted(run.stepId(), outcome.result()), tx.at, tx.history));
                tx.attempt(name, scheduled, MicrometerWorkflowMeters.ATTEMPT_COMPLETED);
                return;
            }
            log.debug("Rollback-only step '{}' of {}/{} failed at attempt {}: {}", run.stepId(), name, run.workflowId(), run.attempt(), recordedFailure.toString());
            recordAttemptFailure(name, run.workflowId(), tx, definition, scheduled, run.attempt(), Failure.of(recordedFailure),
                                 ActivityAttempts.isNonRetryable(scheduled.options().retry(), recordedFailure), null, null, false);
        });
    }

    /**
     * The claim (G35): take the executor's permits (none free: the same message is queued again with its
     * {@link PermitWait} and nothing is recorded), record {@code ActivityStarted}, write the lease row and queue the
     * attempt's {@link ActivityDeadline}. The attempt runs only after the claim commits.
     *
     * @return the claim, or null when there were no permits
     */
    private Claim claim(WorkflowName name, RunActivity run, Tx tx, ActivityScheduled scheduled, RegisteredActivity activity, int permitWaits) {
        var permit = executor.tryAcquire(activity.activityType(), activity.annotation().maxConcurrent());
        if (permit.isEmpty()) {
            var wait = new PermitWait(activity.activityType(), permitWaits + 1);
            var delay = wait.delay(backpressureDelay);
            log.debug("No permit for {} of {} (activity type '{}', wait {}); queued again in {}", run, name, wait.activityType(), wait.waits(), delay);
            var message = message(run.workflowId(), tx.history.size(), run);
            durableQueues.queueMessage(queueName(name), Message.of(run, new MessageMetaData(wait.addedTo(message.getMetaData()))), delay);
            return null;
        }
        try {
            var options = scheduled.options();
            var async = activity.activity() instanceof AsyncActivity<?>;
            var leaseUntil = tx.at.plus(async ? options.startToCloseTimeout() : options.leaseDuration());
            var started = new ActivityStarted(run.stepId(), run.attempt(), workerId, leaseUntil, tx.at);
            limits.checkHistorySize(name, run.workflowId(), tx.history.size(), 1);
            CausationContext.where(tx.eventIdOf(scheduled)).run(() -> tx.store.append(name, run.workflowId(), tx.history.size(), List.of(started)));
            seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
            var key = new ActivityLeases.Key(name, run.workflowId(), tx.generation, run.stepId());
            var checkpoint = ActivityLeases.claim(unitOfWorkFactory.getRequiredUnitOfWork().handle(), key, run.attempt(), workerId, leaseUntil);
            seams.reached(TransitionSeams.Point.LEASE_WRITTEN);
            var deadline = ActivityAttempts.deadline(leaseUntil, tx.at, options.startToCloseTimeout());
            enqueue(name, run.workflowId(), tx.history.size() + 1, new ActivityDeadline(run.workflowId(), tx.generation, run.stepId(), run.attempt()), delayUntil(deadline));
            seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
            return new Claim(permit.get(), key, recordedType(tx.view, name, run.workflowId()), scheduled, activity, run.attempt(), checkpoint.orElse(null),
                             tx.idempotencyKey(name, run.workflowId(), run.stepId()));
        } catch (RuntimeException | Error e) {
            permit.get().release();
            throw e;
        }
    }

    /**
     * Runs a committed claim's attempt on an executor thread, with no unit of work: a heartbeat and the completion each
     * take a connection of their own, only for as long as they need it.
     */
    private void execute(Claim claim) {
        var key = claim.key();
        var context = new ExternalActivityContext(claim.workflowType(), key.workflowId(), key.generation(), key.step(), claim.attempt(), claim.scheduled().options().leaseDuration(),
                                                  clock,
                                                  (attempt, leaseUntil, checkpoint) -> unitOfWorkFactory.withUnitOfWork(uow -> ActivityLeases.renew(uow.handle(), key, attempt,
                                                                                                                                                       leaseUntil, checkpoint)),
                                                  WorkflowJson.mapper(), claim.checkpoint(), claim.idempotencyKey(), tokenSigner);
        var async = claim.activity().activity() instanceof AsyncActivity<?>;
        Object result = null;
        Exception failure = null;
        try {
            if (async) {
                @SuppressWarnings("unchecked")
                var executable = (AsyncActivity<Object>) claim.activity().activity();
                executable.begin(claim.scheduled().request(), context);
            } else {
                @SuppressWarnings("unchecked")
                var executable = (Activity<Object, Object>) claim.activity().activity();
                result = executable.execute(claim.scheduled().request(), context);
                limits.checkPayload("result of step '" + key.step() + "'", key.type(), key.workflowId(), result);   // G49
            }
        } catch (Exception e) {
            failure = e;
        } finally {
            claim.permit().release();
        }
        if (executor.isAbandoned()) {
            // G45: interrupted after the shutdown grace period; the attempt times out at its deadline
            log.debug("Attempt {} of {} was interrupted by stop(); its outcome is not recorded and it times out at its deadline", claim.attempt(), key);
            return;
        }
        if (async && failure == null) {
            // the result arrives through completeActivity / failActivity, or the start-to-close timeout runs out
            return;
        }
        var retry = claim.scheduled().options().retry();
        var outcome = failure == null
                      ? new Outcome(new Fact.ActivityCompleted(key.step(), result), false, false)
                      : Outcome.failed(key.step(), Failure.of(failure), ActivityAttempts.isNonRetryable(retry, failure), false);
        if (failure != null) {
            log.debug("Step '{}' of {}/{} failed at attempt {}: {}", key.step(), key.type(), key.workflowId(), claim.attempt(), failure.toString());
            if (failure instanceof dk.trustworks.essentials.components.workflows.activity.ActivityLeaseLostException) {
                // the outcome is then recorded as ignored (the attempt is fenced), so this is the attempt's only count
                metrics.activityAttempt(key.type(), String.valueOf(claim.scheduled().activityType()), MicrometerWorkflowMeters.ATTEMPT_LEASE_LOST);
            }
        }
        complete(claim, outcome, context.pendingCheckpoint());
    }

    /**
     * Records an attempt's outcome in a unit of work of its own (G37), retried in-process after each of
     * {@link ActivityAttempts#COMPLETION_RETRY_DELAYS} (G43), then left to the attempt's deadline: the attempt then
     * times out and runs again, so an external activity runs at least once.
     */
    private void complete(Claim claim, Outcome outcome, String pendingCheckpoint) {
        var key = claim.key();
        for (int retry = 0; ; retry++) {
            try {
                unitOfWorkFactory.usingUnitOfWork(uow -> transition(key.type(), key.workflowId(), false, Optional.of(key.generation()), tx -> {
                    if (!tx.ignored) {
                        settle(key.type(), key.workflowId(), tx, key.step(), claim.attempt(), outcome, pendingCheckpoint);
                    }
                    return null;
                }));
                return;
            } catch (RuntimeException e) {
                // a broken limit (G49) fails the same way on every try
                if (e instanceof WorkflowLimitExceededException || retry >= ActivityAttempts.COMPLETION_RETRY_DELAYS.size() || !executor.isRunning()) {
                    log.warn("Recording the outcome of attempt {} of step '{}' of {}/{} failed; left to the attempt's deadline", claim.attempt(), key.step(),
                             key.type(), key.workflowId(), e);
                    return;
                }
                log.debug("Recording the outcome of attempt {} of step '{}' of {}/{} failed (try {}); retrying: {}", claim.attempt(), key.step(), key.type(),
                          key.workflowId(), retry + 1, e.toString());
                try {
                    Thread.sleep(ActivityAttempts.COMPLETION_RETRY_DELAYS.get(retry));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Records the outcome of {@code attempt} of {@code step}, fenced by attempt (G37): a result for an attempt that
     * is not the current, claimed one is recorded as {@link FactIgnored}, and so is one for a closed step or a stopped
     * instance (by the transition loop). Of the answers from outside to one attempt only the first ignored one is
     * recorded (G105), so a token that is posted again and again cannot fill the history up to {@code maxHistoryEvents}.
     * A failure follows the step's retry schedule.
     */
    private void settle(WorkflowName name, WorkflowId id, Tx tx, StepId step, int attempt, Outcome outcome, String pendingCheckpoint) {
        var view = tx.view;
        var definition = definitionOf(name, id, view);
        var closed = view.isStopped() || !view.isOpen(step);
        var stale = closed ? Optional.<String>empty() : ActivityAttempts.staleAttempt(view, step, attempt);
        if (outcome.fromOutside() && (closed || stale.isPresent()) && view.hasIgnoredAnswer(step, attempt)) {
            logRepeatedAnswer(name, id, step, attempt);
            tx.outcome = MicrometerWorkflowMeters.TRANSITION_IGNORED;
            return;
        }
        if (closed) {
            tx.appended(tx.loop.transition(definition, id, outcome.fact(), tx.at, tx.history,
                                           outcome.fromOutside() ? FactDetails.ofOutsideAnswer(attempt) : FactDetails.none()));
            return;
        }
        if (stale.isPresent()) {
            log.debug("Ignoring the outcome of {}/{} step '{}': {}", name, id, step, stale.get());
            limits.checkHistorySize(name, id, tx.history.size(), 1);
            tx.store.append(name, id, tx.history.size(), List.of(new FactIgnored(outcome.fact(), stale.get(), tx.at, outcome.fromOutside() ? attempt : null)));
            seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
            tx.outcome = MicrometerWorkflowMeters.TRANSITION_IGNORED;
            return;
        }
        var scheduled = scheduledStep(view, name, id, step);
        CausationContext.where(tx.eventIdOf(scheduled)).run(() -> {
            if (outcome.fact() instanceof Fact.ActivityFailed failed) {
                recordAttemptFailure(name, id, tx, definition, scheduled, attempt, failed.failure(), outcome.nonRetryable(),
                                     new ActivityLeases.Key(name, id, tx.generation, step), pendingCheckpoint, false);
            } else {
                tx.appended(tx.loop.transition(definition, id, outcome.fact(), tx.at, tx.history));
                tx.attempt(name, scheduled, MicrometerWorkflowMeters.ATTEMPT_COMPLETED);
            }
        });
    }

    /**
     * A failed attempt, shared by every kind of activity: the last attempt, or a non-retryable failure, fails the step
     * ({@code ActivityFailed}, decided by the definition); otherwise {@code ActivityAttemptFailed} and the next attempt
     * queued with the backoff as delivery delay. For a claimed attempt ({@code lease} given) the lease row is fenced,
     * so the attempt's next heartbeat fails, and keeps {@code pendingCheckpoint}. The failure is cut (G49) before the
     * definition decides on it, so a replay of the history decides on the same text.
     */
    private void recordAttemptFailure(WorkflowName name, WorkflowId id, Tx tx, WorkflowDefinition<?, ?> definition, ActivityScheduled scheduled, int attempt,
                                      Failure reported, boolean nonRetryable, ActivityLeases.Key lease, String pendingCheckpoint, boolean timedOut) {
        var failure = TransitionLimits.bounded(reported);
        var retry = scheduled.options().retry();
        if (nonRetryable || attempt >= retry.maxAttempts()) {
            // the lease row goes with the closed step, in transition()
            tx.appended(tx.loop.transition(definition, id, new Fact.ActivityFailed(scheduled.step(), failure), tx.at, tx.history));
            tx.attempt(name, scheduled, timedOut ? MicrometerWorkflowMeters.ATTEMPT_TIMED_OUT : MicrometerWorkflowMeters.ATTEMPT_FAILED);
            return;
        }
        var delay = backoff(retry, attempt);
        var attemptFailed = new ActivityAttemptFailed(scheduled.step(), attempt, failure, tx.at.plus(delay), tx.at);
        limits.checkHistorySize(name, id, tx.history.size(), 1);
        tx.store.append(name, id, tx.history.size(), List.of(attemptFailed));
        seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
        tx.outcome = MicrometerWorkflowMeters.TRANSITION_APPLIED;
        tx.attempt(name, scheduled, timedOut ? MicrometerWorkflowMeters.ATTEMPT_TIMED_OUT : MicrometerWorkflowMeters.ATTEMPT_RETRIED);
        if (lease != null) {
            ActivityLeases.fence(unitOfWorkFactory.getRequiredUnitOfWork().handle(), lease, attempt, pendingCheckpoint);
        }
        enqueue(name, id, tx.history.size() + 1, new RunActivity(id, tx.generation, scheduled.step(), attempt + 1), delay);
        seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
    }

    /**
     * The deadline check (G39): first, without a lock, the step's lease row ({@link ActivityAttempts#attemptClosed}); a
     * closed attempt's deadline is acknowledged with no transition. Then a current, claimed attempt whose lease and
     * start-to-close timeout have not run out
     * gets its deadline message queued again for the new deadline; one that has run out is fenced and recorded as a
     * timeout, which follows the step's retry schedule.
     */
    private void activityDeadline(WorkflowName name, ActivityDeadline queued, long order) {
        // Cheap check first: most deadlines come due long after their attempt finished. A closed, fenced or taken-over
        // lease row means there is nothing to time out, so neither the head row nor the history is touched. No row at
        // all goes the locked way below, unchanged (G39)
        var queuedKey = new ActivityLeases.Key(name, queued.workflowId(), queued.generation(), queued.stepId());
        if (ActivityAttempts.attemptClosed(ActivityLeases.find(unitOfWorkFactory.getRequiredUnitOfWork().handle(), queuedKey), queued.attempt())) {
            log.debug("Ignoring {} of {}: its lease row shows the attempt has closed", queued, name);
            return;
        }
        transition(name, queued.workflowId(), false, Optional.of(queued.generation()), tx -> {
            if (tx.ignored) {
                return null;
            }
            var step = mappedStep(name, tx, order, queued.stepId(), queued);
            if (step == null) {
                return null;
            }
            var deadline = step.equals(queued.stepId()) ? queued : new ActivityDeadline(queued.workflowId(), queued.generation(), step, queued.attempt());
            var view = tx.view;
            if (view.isStopped() || !view.isOpen(step) || ActivityAttempts.staleAttempt(view, step, deadline.attempt()).isPresent()) {
                log.debug("Ignoring {} of {}: the attempt is no longer current", deadline, name);
                return null;
            }
            var scheduled = scheduledStep(view, name, deadline.workflowId(), step);
            var started = view.started(step)
                              .orElseThrow(() -> new IllegalArgumentException("Workflow '" + name + "/" + deadline.workflowId() +
                                                                              "' has no ActivityStarted for step '" + step + "' in its history (deadline of attempt " +
                                                                              deadline.attempt() + ")"));
            var key = new ActivityLeases.Key(name, deadline.workflowId(), tx.generation, step);
            var lease = ActivityLeases.lock(unitOfWorkFactory.getRequiredUnitOfWork().handle(), key);
            var startToClose = scheduled.options().startToCloseTimeout();
            if (lease.isPresent() && lease.get().attempt() == deadline.attempt() && lease.get().leaseUntil() != null) {
                var due = ActivityAttempts.deadline(lease.get().leaseUntil(), started.at(), startToClose);
                if (tx.at.isBefore(due)) {
                    enqueue(name, deadline.workflowId(), tx.history.size(), deadline, delayUntil(due));
                    seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
                    return null;
                }
            }
            var reason = tx.at.isBefore(started.at().plus(startToClose))
                         ? "attempt " + deadline.attempt() + " of step '" + step + "' timed out: its lease ran out with no heartbeat"
                         : "attempt " + deadline.attempt() + " of step '" + step + "' timed out: its start-to-close timeout of " + startToClose + " ran out";
            log.debug("{}/{}: {}", name, deadline.workflowId(), reason);
            var definition = definitionOf(name, deadline.workflowId(), view);
            CausationContext.where(tx.eventIdOf(scheduled)).run(
                    () -> recordAttemptFailure(name, deadline.workflowId(), tx, definition, scheduled, deadline.attempt(), Failure.timeout(reason), false, key, null, true));
            return null;
        });
    }

    private void fireTimer(WorkflowName name, FireTimer queued, long order) {
        transition(name, queued.workflowId(), false, Optional.of(queued.generation()), tx -> {
            if (tx.ignored) {
                return null;
            }
            var timer = UpgradedHistory.mapTimer(tx.history, order, queued.timerId());
            if (timer.isEmpty()) {
                log.debug("Ignoring {} of {}: an upgrade dropped timer '{}'", queued, name, queued.timerId());
                tx.ignored = true;
                return null;
            }
            var fire = timer.get().equals(queued.timerId()) ? queued : new FireTimer(queued.workflowId(), queued.generation(), timer.get(), queued.dueAt());
            var view = tx.view;
            var dueAt = view.pendingTimers().get(fire.timerId());
            if (view.isStopped() || dueAt == null || !dueAt.equals(fire.dueAt())) {
                log.debug("Ignoring {} of {}: the timer is not pending with this due time", fire, name);
                return null;
            }
            var definition = definitionOf(name, fire.workflowId(), view);
            return CausationContext.where(tx.timerStartedEventId(fire.timerId())).call(() -> {
                tx.appended(tx.loop.transition(definition, fire.workflowId(), new Fact.TimerFired(fire.timerId()), tx.at, tx.history));
                return null;
            });
        });
    }

    /**
     * Queues the work an instance waits for: per open step its current attempt's {@link RunActivity}, or, when that
     * attempt is already claimed, its {@link ActivityDeadline} (G40); per pending timer its {@link FireTimer}.
     */
    private void resume(WorkflowName name, Resume resume) {
        transition(name, resume.workflowId(), false, Optional.of(resume.generation()), tx -> {
            if (!tx.ignored && tx.view.status() == WorkflowInstanceStatus.DIVERGED) {
                // G72: decide runs again for the fact that diverged; still diverging leaves the instance as it is
                try {
                    tx.appended(tx.loop.resumeDiverged(definitionOf(name, resume.workflowId(), tx.view), resume.workflowId(), "resumed", tx.at, tx.history));
                } catch (WorkflowUpgradeRefusedException e) {
                    log.warn("{}", e.getMessage());
                    tx.ignored = true;
                }
                return null;
            }
            if (tx.ignored || tx.view.isStopped()) {
                return null;
            }
            var order = tx.history.size();
            for (var open : tx.view.openSteps()) {
                var attempt = tx.view.currentAttempt(open.step());
                var claimed = tx.view.started(open.step()).filter(s -> s.attempt() == attempt).isPresent();
                enqueue(name, resume.workflowId(), order, claimed ? new ActivityDeadline(resume.workflowId(), tx.generation, open.step(), attempt)
                                                                 : new RunActivity(resume.workflowId(), tx.generation, open.step(), attempt), Duration.ZERO);
            }
            tx.view.pendingTimers().forEach((timer, dueAt) -> enqueue(name, resume.workflowId(), order, new FireTimer(resume.workflowId(), tx.generation, timer, dueAt),
                                                                      delayUntil(dueAt)));
            seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
            return null;
        });
    }

    // ------------------------------------------------------------------------------------------------ transition core

    private void factTransition(WorkflowName type, WorkflowId id, Fact fact) {
        factTransition(type, id, fact, FactDetails.none());
    }

    private void factTransition(WorkflowName type, WorkflowId id, Fact fact, FactDetails details) {
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        inUnitOfWork(() -> transition(type, id, false, Optional.empty(), tx -> {
            requireExisting(type, id, tx);
            // G156: a redelivery of a signal the instance already received is recorded as ignored instead of being refused
            // because the instance stopped. It still fails when the instance's version is not registered or its history is
            // full
            if (tx.view.isStopped() && !tx.view.hasReceivedSignal(details.signalId())) {
                throw new IllegalStateException("Workflow " + type + "/" + id + " is " + tx.view.status() + "; " +
                                                fact.getClass().getSimpleName() + " refused");
            }
            tx.appended(tx.loop.transition(definitionOf(type, id, tx.view), id, fact, tx.at, tx.history, details));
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
        var unitOfWork = unitOfWorkFactory.getRequiredUnitOfWork();
        var handle = unitOfWork.handle();
        for (int attempt = 1; ; attempt++) {
            // The unit of work's savepoint: a try that is rolled back must not leave its events to be published
            unitOfWork.savepoint(TRANSITION_SAVEPOINT);
            try {
                var tx = new Tx();
                tx.inserted = insertHead && handle.createUpdate("INSERT INTO " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                                                        " (type_name, workflow_id, generation) VALUES (:type, :id, 0) ON CONFLICT DO NOTHING")
                                                  .bind("type", type.toString())
                                                  .bind("id", id.toString())
                                                  .execute() == 1;
                // One statement locks the head row and reads its generation's snapshot (phase 11, Q2.1)
                var head = snapshotEvery > 0 ? WorkflowSnapshots.lockHeadWithSnapshot(handle, type, id)
                                             : readGeneration(type, id, true).map(g -> new WorkflowSnapshots.LockedHead(g, Optional.empty()));
                // Not before the lock: a claim counts its lease and deadline from this time, and a wait for the head row must
                // not use them up
                tx.at = clock.instant();
                tx.generation = head.map(WorkflowSnapshots.LockedHead::generation).orElse(-1);
                tx.loop = loop.generation(Math.max(tx.generation, 0));
                tx.store = historyStore.generation(Math.max(tx.generation, 0));
                seams.reached(TransitionSeams.Point.HEAD_LOCKED);
                if (expectedGeneration.isPresent() && expectedGeneration.get() != tx.generation) {
                    log.debug("Ignoring a message for generation {} of {}/{}: the current generation is {}", expectedGeneration.get(), type, id, tx.generation);
                    tx.ignored = true;
                    tx.entries = List.of();
                    tx.history = List.of();
                } else if (tx.generation < 0) {
                    tx.entries = List.of();
                    tx.history = List.of();
                } else {
                    loadHistory(type, id, tx, head.flatMap(WorkflowSnapshots.LockedHead::snapshot));
                }
                tx.view = HistoryView.of(tx.history);
                seams.reached(TransitionSeams.Point.HISTORY_LOADED);
                if (expectedGeneration.isPresent() && !tx.ignored && tx.view.type().isPresent() && registry.definition(tx.view.type().get()).isEmpty()) {
                    // VERSION_MISSING (allow-missing-versions): the queue handler re-queues the message to wait (G153)
                    throw new VersionMissingException("Workflow " + type + "/" + id + " runs version " + tx.view.type().get().version() +
                                                      ", which is not registered in this deployment");
                }
                var result = body.apply(tx);
                if (tx.result != null && TransitionLoop.continuedAsNew(tx.result).isPresent()) {
                    continueAsNew(type, id, tx);
                } else if (tx.result != null) {
                    snapshotIfDue(type, id, tx);
                    seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
                    dropLeases(type, id, tx);
                    enqueueEffects(type, id, tx);
                    seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
                }
                unitOfWork.releaseSavepoint(TRANSITION_SAVEPOINT);
                countAfterCommit(type, tx);
                return result;
            } catch (ConcurrentHistoryAppendException e) {
                rollBack(unitOfWork);
                if (attempt >= maxTransitionAttempts) {
                    metrics.transition(type, MicrometerWorkflowMeters.TRANSITION_FAILED);
                    throw e;
                }
                metrics.transitionRetry(type);
                log.debug("Transition of {}/{} lost its optimistic append (attempt {} of {}); retrying", type, id, attempt, maxTransitionAttempts);
            } catch (RuntimeException | Error e) {
                rollBack(unitOfWork);
                metrics.transition(type, e instanceof WorkflowLimitExceededException ? MicrometerWorkflowMeters.TRANSITION_LIMIT
                                         : e instanceof VersionMissingException ? MicrometerWorkflowMeters.TRANSITION_IGNORED
                                         : MicrometerWorkflowMeters.TRANSITION_FAILED);
                throw e;
            }
        }
    }

    /**
     * Phase 8 (decisions G3, G9, G98-G100): the transition appended {@code WorkflowContinuedAsNew} to generation n; in
     * the same savepoint, the old generation's snapshot rows and leases are deleted, the head row moves to n+1, and
     * generation n+1 starts (stream {@code <id>~<n+1>}, {@code WorkflowStarted} with the new input, the same version
     * and business key, and the signal ids handed on (G156)) with its first {@code decide}, whose effects are enqueued for n+1. The signals generation n left
     * unconsumed are delivered to n+1 there too, one transition each; when one of them makes n+1 continue as new as well,
     * the head row moves on to the newest generation, and only that one's effects are enqueued. The old generation's open
     * steps and pending timers are abandoned: their queue messages carry generation n and are acknowledged and ignored
     * on delivery.
     */
    private void continueAsNew(WorkflowName type, WorkflowId id, Tx tx) {
        var handle = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        var closedView = tx.result.view();
        var definition = definitionOf(type, id, closedView);
        var continuation = tx.loop.continueAsNew(definition, id, tx.result, closedView.businessKey().orElse(null));
        var next = new Tx();
        next.at = tx.at;
        next.generation = continuation.generation();
        next.loop = loop.generation(next.generation);
        next.store = historyStore.generation(next.generation);
        next.entries = List.of();
        next.history = List.of();
        next.view = HistoryView.of(List.of());
        next.appended(continuation.lastGeneration());
        seams.reached(TransitionSeams.Point.HISTORY_APPENDED);
        WorkflowSnapshots.deleteBefore(handle, type, id, next.generation);
        dropLeases(type, id, tx);
        handle.createUpdate("UPDATE " + DurableWorkflowsSchemaContributor.INSTANCE_HEADS_TABLE +
                                    " SET generation = :generation WHERE type_name = :type AND workflow_id = :id")
              .bind("generation", next.generation)
              .bind("type", type.toString())
              .bind("id", id.toString())
              .execute();
        enqueueEffects(type, id, next);
        seams.reached(TransitionSeams.Point.MESSAGES_ENQUEUED);
        tx.continued = true;
        log.debug("Workflow {}/{} continued as new: generation {} closed, generation {} started", type, id, tx.generation, next.generation);
    }

    /**
     * Hands a transition's counts to the unit of work, which records them once it commits: a transition rolled back
     * with its unit of work is not counted as applied. Its outcome is taken from what it appended.
     */
    private void countAfterCommit(WorkflowName type, Tx tx) {
        if (metrics == WorkflowMetrics.NONE) {
            return;
        }
        var outcome = tx.continued ? MicrometerWorkflowMeters.TRANSITION_CONTINUED
                      : tx.result != null
                      ? tx.result.ignored() ? MicrometerWorkflowMeters.TRANSITION_IGNORED
                                            : tx.result.appended().stream().anyMatch(e -> e instanceof HistoryEvent.WorkflowDiverged)
                                              ? MicrometerWorkflowMeters.TRANSITION_DIVERGED : MicrometerWorkflowMeters.TRANSITION_APPLIED
                      : tx.ignored ? MicrometerWorkflowMeters.TRANSITION_IGNORED : tx.outcome;
        if (outcome == null && tx.attempts.isEmpty()) {
            return;
        }
        var counts = new PendingCounts(type, outcome, List.copyOf(tx.attempts));
        unitOfWorkFactory.getRequiredUnitOfWork().registerLifecycleCallbackForResource(counts, metersCallback);
    }

    private static void rollBack(EventStoreUnitOfWork unitOfWork) {
        try {
            unitOfWork.rollbackToSavepoint(TRANSITION_SAVEPOINT);
        } catch (RuntimeException e) {
            log.debug("Rolling back to savepoint {} failed: {}", TRANSITION_SAVEPOINT, e.toString());
        }
    }

    /**
     * Ends the lease rows the transition made obsolete: a closed step's row is closed (kept for its deadline's cheap
     * check, {@link ActivityLeases#close}), every row of an instance that stopped is deleted.
     * Only for an instance with a claimed attempt, so a workflow of transactional activities issues no statement.
     */
    private void dropLeases(WorkflowName type, WorkflowId id, Tx tx) {
        if (!tx.view.hasClaimedAttempts()) {
            return;
        }
        var handle = unitOfWorkFactory.getRequiredUnitOfWork().handle();
        if (tx.result.view().isStopped()) {
            ActivityLeases.deleteInstance(handle, type, id);
            return;
        }
        for (var event : tx.result.appended()) {
            var closed = switch (event) {
                case HistoryEvent.ActivityCompleted c -> c.step();
                case HistoryEvent.ActivityFailed f -> f.step();
                default -> null;
            };
            if (closed != null && tx.view.started(closed).isPresent()) {
                ActivityLeases.close(handle, new ActivityLeases.Key(type, id, tx.generation, closed));
            }
        }
    }

    /**
     * Loads the instance's history into {@code tx}: its snapshot and the tail after it when a usable snapshot exists
     * (phase 8; {@code row} was read with the head row's lock), else every entry. The tail is read from the snapshot's last entry on, which must exist and carry the
     * snapshot's last timestamp; otherwise the snapshot does not describe this history and is ignored.
     */
    private void loadHistory(WorkflowName type, WorkflowId id, Tx tx, Optional<WorkflowSnapshots.Row> row) {
        tx.snapshotSize = 0;
        if (snapshotEvery > 0) {
            var snapshot = row.flatMap(r -> WorkflowSnapshots.decode(r.format(), r.size(), r.view(), r.state()));
            if (snapshot.isPresent()) {
                var fromLast = tx.store.loadEntriesFrom(type, id, snapshot.get().size() - 1);
                var lastAt = snapshot.get().view().lastAt();
                if (!fromLast.isEmpty() && Objects.equals(fromLast.getFirst().event().at(), lastAt)) {
                    var tail = fromLast.subList(1, fromLast.size());
                    tx.entries = new ArrayList<>(tail);
                    tx.entriesOffset = snapshot.get().size();
                    var store = tx.store;
                    tx.loadAllEntries = () -> store.loadEntries(type, id);
                    tx.loadEntry = order -> store.loadEntry(type, id, order);
                    tx.history = new SnapshottedHistory(snapshot.get(), tail.stream().map(EventLogHistoryStore.Entry::event).toList(), tx::materialize);
                    tx.snapshotSize = snapshot.get().size();
                    metrics.snapshotLoaded(type, true);
                    return;
                }
                log.warn("Ignoring the history snapshot of {}/{} at size {}: the history does not reach it; the full history is folded instead",
                         type, id, snapshot.get().size());
            }
            if (row.isPresent()) {
                metrics.snapshotLoaded(type, false);
            }
        }
        tx.entries = tx.store.loadEntries(type, id);
        tx.history = tx.entries.stream().map(EventLogHistoryStore.Entry::event).toList();
    }

    /**
     * Writes a snapshot of the instance's folded state when the transition took its history {@code snapshotEvery}
     * entries or more past the last snapshot (phase 8); in the transition's own transaction, so it never describes a
     * history that was rolled back.
     */
    private void snapshotIfDue(WorkflowName type, WorkflowId id, Tx tx) {
        if (snapshotEvery <= 0 || tx.result.view() == null) {
            return;
        }
        var view = tx.result.view();
        if (view.size() - tx.snapshotSize < snapshotEvery || view.size() != tx.history.size() + tx.result.appended().size() || view.type().isEmpty()) {
            return;
        }
        var definition = registry.definition(view.type().get());
        if (definition.isEmpty()) {
            return;
        }
        WorkflowSnapshots.encode(definition.get(), view, tx.result.state(), WorkflowSnapshots.upgrades(tx.history, tx.result.appended()))
                         .ifPresent(encoded -> {
                             WorkflowSnapshots.save(unitOfWorkFactory.getRequiredUnitOfWork().handle(), type, id, tx.generation, encoded);
                             metrics.snapshotWritten(type);
                         });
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

    /**
     * Enqueues the messages of what the transition appended. The messages due at once go in one
     * {@code queueMessages} call (phase 11, Q2.1: one batch instead of a call per message); a timer that is not yet
     * due goes alone, as the queues take one delivery delay per call.
     */
    private void enqueueEffects(WorkflowName type, WorkflowId id, Tx tx) {
        var order = tx.history.size();
        List<Message> dueNow = null;
        var index = 0;
        for (var event : tx.result.appended()) {
            index++;
            if (event instanceof HistoryEvent.WorkflowUpgraded) {
                // a step the newer version schedules in the upgrade's own transition is named by its newer id: its
                // message must not be mapped through this upgrade's step id map again
                order = tx.history.size() + index;
            }
            var due = switch (event) {
                case ActivityScheduled scheduled -> message(id, order, new RunActivity(id, tx.generation, scheduled.step(), 1));
                case TimerStarted timer -> {
                    var delay = delayUntil(timer.dueAt());
                    var message = message(id, order, new FireTimer(id, tx.generation, timer.timer(), timer.dueAt()));
                    if (!delay.isZero()) {
                        durableQueues.queueMessage(queueName(type), message, delay);
                        yield null;
                    }
                    yield message;
                }
                default -> null;
            };
            if (due != null) {
                if (dueNow == null) {
                    dueNow = new ArrayList<>(2);
                }
                dueNow.add(due);
            }
            order++;
        }
        if (dueNow == null) {
            return;
        }
        if (dueNow.size() == 1) {
            durableQueues.queueMessage(queueName(type), dueNow.getFirst(), Duration.ZERO);
        } else {
            durableQueues.queueMessages(queueName(type), dueNow, Duration.ZERO);
        }
    }

    private static Message message(WorkflowId id, long order, Object payload) {
        return Message.of(payload, MessageMetaData.of(WORKFLOW_ID_METADATA_KEY, id.toString(), HISTORY_ORDER_METADATA_KEY, String.valueOf(order)));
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
        return ActivityAttempts.backoff(retry, failedAttempt);
    }

    private WorkflowDefinition<?, ?> definitionOf(WorkflowName type, WorkflowId id, HistoryView view) {
        var recorded = recordedType(view, type, id);
        return registry.definition(recorded)
                       .orElseThrow(() -> new IllegalStateException("Workflow " + type + "/" + id + " runs version " + recorded.version() +
                                                                    ", which is not registered in this deployment"));
    }

    private WorkflowDefinition<?, ?> latestDefinition(Class<? extends WorkflowDefinition<?, ?>> definitionClass) {
        var type = typeOf(definitionClass);
        return registry.latest(type.name())
                       .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type.name() + "' (definition " + definitionClass.getName() +
                                                                       ") has no registered version"));
    }

    /**
     * The type and version the instance runs: the one recorded by its {@code WorkflowStarted}, or by its last
     * {@code WorkflowUpgraded} when it was upgraded. The absence of a {@code WorkflowStarted} is a corrupt history, which
     * no retry can repair, so it is an {@link IllegalArgumentException}: a queued transition is dead-lettered on its
     * first delivery.
     */
    private static WorkflowType recordedType(HistoryView view, WorkflowName type, WorkflowId id) {
        return view.type()
                   .orElseThrow(() -> new IllegalArgumentException("Workflow '" + type + "/" + id + "' has no WorkflowStarted in its history"));
    }

    /**
     * The {@code ActivityScheduled} of an open step. Its absence is a corrupt history, as in {@link #recordedType}.
     */
    private static HistoryEvent.ActivityScheduled scheduledStep(HistoryView view, WorkflowName type, WorkflowId id, StepId step) {
        return view.scheduled(step)
                   .orElseThrow(() -> new IllegalArgumentException("Workflow '" + type + "/" + id + "' has no ActivityScheduled for step '" + step +
                                                                   "' in its history"));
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

    /**
     * A message's instance runs a version this deployment does not register (G153); an {@link IllegalStateException}
     * for every caller but the queue handler, which makes the message wait instead
     */
    private static final class VersionMissingException extends IllegalStateException {
        VersionMissingException(String message) {
            super(message);
        }
    }

    /** The state of one transition attempt */
    private static final class Tx {
        Instant                          at;
        boolean                          inserted;
        boolean                          ignored;
        int                              generation;
        /** The loop and the store of {@link #generation} (0 while the instance does not exist) */
        TransitionLoop                   loop;
        EventLogHistoryStore             store;
        /** The transition closed its generation and started the next (phase 8) */
        boolean                          continued;
        /** The history entries from position {@link #entriesOffset} on: all of them, or a snapshot's tail */
        List<EventLogHistoryStore.Entry> entries;
        int                              entriesOffset;
        /** Loads every entry when {@link #entries} holds only a snapshot's tail */
        java.util.function.Supplier<List<EventLogHistoryStore.Entry>> loadAllEntries;
        /** Loads the one entry at a position when {@link #entries} holds only a snapshot's tail */
        Function<Integer, EventLogHistoryStore.Entry> loadEntry;
        /** The entries {@link #loadEntry} loaded, by position */
        final Map<Integer, EventLogHistoryStore.Entry> loadedEntries = new HashMap<>(2);
        /** The size the loaded snapshot covers; 0: none */
        int                              snapshotSize;
        List<HistoryEvent>               history;
        HistoryView                      view;
        TransitionResult<?>              result;
        /** The transition's outcome when it appended history without a {@link #result}; null: not counted */
        String                           outcome;
        /** Activity attempts recorded by this transition, counted after commit: {type, activity, outcome} */
        final List<String[]>             attempts = new ArrayList<>(1);

        void appended(TransitionResult<?> result) {
            this.result = result;
        }

        void attempt(WorkflowName type, ActivityScheduled scheduled, String outcome) {
            attempts.add(new String[]{type.toString(), String.valueOf(scheduled.activityType()), outcome});
        }

        /** Loads every entry (once), for a lookup the snapshot's tail cannot answer; returns the full history */
        List<HistoryEvent> materialize() {
            if (entriesOffset > 0) {
                entries = loadAllEntries.get();
                entriesOffset = 0;
            }
            return entries.stream().map(EventLogHistoryStore.Entry::event).toList();
        }

        /** The stored entry at {@code order}; one the snapshot covers is read alone, once, never with the whole prefix */
        private EventLogHistoryStore.Entry entryAt(int order) {
            return order >= entriesOffset ? entries.get(order - entriesOffset) : loadedEntries.computeIfAbsent(order, loadEntry);
        }

        /**
         * The event id of an open step's {@code ActivityScheduled}, found by its position: after an upgrade renamed the
         * step, the view holds a mapped copy of the stored record, and a snapshot may cover the record
         */
        Optional<EventId> eventIdOf(ActivityScheduled scheduled) {
            return eventIdAt(view.openStepOrder(scheduled.step()));
        }

        /** The event id of a pending timer's {@code TimerStarted}, found as {@link #eventIdOf} finds a step's */
        Optional<EventId> timerStartedEventId(TimerId timer) {
            return eventIdAt(view.pendingTimerOrder(timer));
        }

        private Optional<EventId> eventIdAt(OptionalInt order) {
            return order.isPresent() ? Optional.of(entryAt(order.getAsInt()).eventId()) : Optional.empty();
        }

        /**
         * An open step's idempotency key in this {@link #generation}, built from its original id so an upgrade that renames the
         * step does not change it, and from which scheduling under that id it is, so a step scheduled after an upgrade dropped
         * or renamed the one that had the id gets a key of its own
         */
        String idempotencyKey(WorkflowName type, WorkflowId workflowId, StepId step) {
            return ExternalActivityContext.idempotencyKey(type, workflowId, generation, originalStep(step), view.openStepScheduling(step).orElse(1));
        }

        /** {@link UpgradedHistory#originalStep} of an open step, without reading the entries a snapshot covers but the step's own */
        private StepId originalStep(StepId step) {
            var order = view.openStepOrder(step);
            if (order.isEmpty() || !UpgradedHistory.hasUpgrades(history)) {
                return UpgradedHistory.originalStep(history, step);
            }
            return ((ActivityScheduled) entryAt(order.getAsInt()).event()).step();
        }
    }

    private record TransactionalActivityContext(WorkflowType workflowType, WorkflowId workflowId, int generation, StepId stepId, int attempt, String idempotencyKey,
                                                ActivityTokenSigner tokenSigner)
            implements ActivityContext {

        @Override
        public ActivityToken token() {
            return tokenSigner.sign(new ActivityToken(workflowType.name(), workflowId, generation, stepId, attempt));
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
     * A claimed attempt, handed to the executor once its claim commits.
     *
     * @param checkpoint the step's checkpoint as JSON when the attempt was claimed; null for none
     */
    private record Claim(ActivityExecutor.Permit permit, ActivityLeases.Key key, WorkflowType workflowType, ActivityScheduled scheduled,
                         RegisteredActivity activity, int attempt, String checkpoint, String idempotencyKey) {
    }

    /**
     * An attempt's outcome: {@code Fact.ActivityCompleted} or {@code Fact.ActivityFailed}.
     *
     * @param fromOutside given through {@code completeActivity} or {@code failActivity}, not by the engine's own executor
     */
    private record Outcome(Fact fact, boolean nonRetryable, boolean fromOutside) {
        /** A failed attempt, its failure cut to the size the history records (G49), also when it is recorded as ignored */
        static Outcome failed(StepId step, Failure failure, boolean nonRetryable, boolean fromOutside) {
            return new Outcome(new Fact.ActivityFailed(step, TransitionLimits.bounded(failure)), nonRetryable, fromOutside);
        }
    }

    /** A transition's counts, recorded by {@link MetersCallback} after the commit */
    private record PendingCounts(WorkflowName type, String outcome, List<String[]> attempts) {
    }

    /** Records a committed transition's counts; never fails the commit */
    private final class MetersCallback implements UnitOfWorkLifecycleCallback<PendingCounts> {
        @Override
        public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<PendingCounts> counts) {
            return BeforeCommitProcessingStatus.COMPLETED;
        }

        @Override
        public void afterCommit(UnitOfWork unitOfWork, List<PendingCounts> counts) {
            for (var count : counts) {
                try {
                    if (count.outcome() != null) {
                        metrics.transition(count.type(), count.outcome());
                    }
                    for (var attempt : count.attempts()) {
                        metrics.activityAttempt(count.type(), attempt[1], attempt[2]);
                    }
                } catch (RuntimeException e) {
                    log.warn("Recording the meters of a transition of {} failed", count.type(), e);
                }
            }
        }

        @Override
        public void beforeRollback(UnitOfWork unitOfWork, List<PendingCounts> counts, Throwable causeOfTheRollback) {
        }

        @Override
        public void afterRollback(UnitOfWork unitOfWork, List<PendingCounts> counts, Throwable causeOfTheRollback) {
        }

        @Override
        public boolean hasPendingChanges(PendingCounts counts) {
            return false;
        }
    }

    /**
     * Starts a claim's attempt after the claim has committed, and gives its permits back when it rolled back.
     */
    private final class ClaimCallback implements UnitOfWorkLifecycleCallback<Claim> {
        @Override
        public BeforeCommitProcessingStatus beforeCommit(UnitOfWork unitOfWork, List<Claim> claims) {
            return BeforeCommitProcessingStatus.COMPLETED;
        }

        @Override
        public void afterCommit(UnitOfWork unitOfWork, List<Claim> claims) {
            for (var claim : claims) {
                try {
                    seams.reached(TransitionSeams.Point.CLAIM_COMMITTED);
                    if (!executor.submit(claim.permit(), () -> execute(claim))) {
                        log.debug("The activity executor is stopped; attempt {} of {} is left to its deadline", claim.attempt(), claim.key());
                    }
                } catch (RuntimeException | Error e) {
                    claim.permit().release();
                    log.warn("Attempt {} of {} was claimed but not started; left to its deadline: {}", claim.attempt(), claim.key(), e.toString());
                }
            }
        }

        @Override
        public void beforeRollback(UnitOfWork unitOfWork, List<Claim> claims, Throwable causeOfTheRollback) {
        }

        @Override
        public void afterRollback(UnitOfWork unitOfWork, List<Claim> claims, Throwable causeOfTheRollback) {
            claims.forEach(claim -> claim.permit().release());
        }

        @Override
        public boolean hasPendingChanges(Claim claim) {
            return false;
        }
    }

    /**
     * Builds an {@link EventLogDurableWorkflows}. Required: {@link #setRegistry}, {@link #setEventStore},
     * {@link #setDurableQueues}. The durable queues must use the event store's unit-of-work factory, so a queue
     * handler's acknowledgement and the transition commit together.
     */
    public static final class Builder {
        /** Default {@link #setParallelConsumers(int)} */
        public static final int      DEFAULT_PARALLEL_CONSUMERS        = 4;
        /** Default {@link #setMaxTransitionAttempts(int)} */
        public static final int      DEFAULT_MAX_TRANSITION_ATTEMPTS   = 3;
        /** Default {@link #setMaxConcurrentActivities(int)} */
        public static final int      DEFAULT_MAX_CONCURRENT_ACTIVITIES = 256;
        /** Default {@link #setBackpressureDelay(Duration)} */
        public static final Duration DEFAULT_BACKPRESSURE_DELAY        = Duration.ofMillis(500);
        /** Default {@link #setShutdownGracePeriod(Duration)} */
        public static final Duration DEFAULT_SHUTDOWN_GRACE_PERIOD     = Duration.ofSeconds(30);

        private WorkflowRegistry                                                registry;
        private ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore;
        private DurableQueues                                                   durableQueues;
        private Clock                                                           clock                 = Clock.systemUTC();
        private RedeliveryPolicy                                                redeliveryPolicy      = RedeliveryPolicy.exponentialBackoff(Duration.ofMillis(200), Duration.ofMillis(200), 2.0,
                                                                                                                         Duration.ofSeconds(30), 20);
        private int                                                             parallelConsumers     = DEFAULT_PARALLEL_CONSUMERS;
        private final Map<WorkflowName, Integer>                                parallelConsumersPerType = new HashMap<>();
        private int                                                             maxTransitionAttempts = DEFAULT_MAX_TRANSITION_ATTEMPTS;
        private SchemaOwnership                                                 schemaOwnership       = SchemaOwnership.COMPONENT;
        private DeterminismVerification                                         determinism           = DeterminismVerification.off();
        private int                                                             maxConcurrentActivities = DEFAULT_MAX_CONCURRENT_ACTIVITIES;
        private Duration                                                        backpressureDelay     = DEFAULT_BACKPRESSURE_DELAY;
        private Duration                                                        shutdownGracePeriod   = DEFAULT_SHUTDOWN_GRACE_PERIOD;
        private int                                                             maxScheduledPerTransition = TransitionLimits.DEFAULT_MAX_SCHEDULED_PER_TRANSITION;
        private int                                                             maxPayloadBytes       = TransitionLimits.DEFAULT_MAX_PAYLOAD_BYTES;
        private int                                                             maxHistoryEvents      = TransitionLimits.DEFAULT_MAX_HISTORY_EVENTS;
        private int                                                             snapshotEvery         = WorkflowSnapshots.DEFAULT_SNAPSHOT_EVERY;
        private String                                                          workerId              = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        private boolean                                                         instancesView         = true;
        private boolean                                                         allowMissingVersions;
        private dk.trustworks.essentials.components.eventlog.EventLog           eventLog;
        private io.micrometer.core.instrument.MeterRegistry                     meterRegistry;
        private ActivityTokenKeys                                               activityTokenKeys;
        private boolean                                                         acceptUnsignedTokens;
        private dk.trustworks.essentials.components.eventlog.PageTransactionSource pageTransactions;
        private Duration                                                        instancesGaugeRefreshInterval = Duration.ofSeconds(30); // not MicrometerWorkflowMeters.DEFAULT_...: that would load Micrometer classes without a registry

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
         *                         definition, a bug in a definition: G5, G23); an activity's own failures follow its
         *                         {@code RetrySchedule}. A message of an instance whose version is not registered
         *                         (allow-missing-versions) waits at this policy's delays but never uses up its
         *                         redeliveries (G153)
         */
        public Builder setRedeliveryPolicy(RedeliveryPolicy redeliveryPolicy) {
            this.redeliveryPolicy = redeliveryPolicy;
            return this;
        }

        /**
         * @param parallelConsumers handlers of each workflow type's queue ({@code wf:<name>}) per engine, 1 or more;
         *                          {@value #DEFAULT_PARALLEL_CONSUMERS} by default. A type can override it with
         *                          {@link #setParallelConsumers(WorkflowName, int)}
         */
        public Builder setParallelConsumers(int parallelConsumers) {
            if (parallelConsumers < 1) {
                throw new IllegalArgumentException("parallelConsumers must be 1 or higher");
            }
            this.parallelConsumers = parallelConsumers;
            return this;
        }

        /**
         * Overrides {@link #setParallelConsumers(int)} for one workflow type's queue ({@code wf:<name>}), e.g. a type
         * that runs far more transitions per second than the others. {@link EventLogDurableWorkflows#start()} refuses an override for a type
         * the registry does not register.
         *
         * @param type              the workflow type name (all its versions share the queue)
         * @param parallelConsumers handlers of that queue per engine, 1 or more
         */
        public Builder setParallelConsumers(WorkflowName type, int parallelConsumers) {
            requireNonNull(type, "No type provided");
            if (parallelConsumers < 1) {
                throw new IllegalArgumentException("parallelConsumers of " + type + " must be 1 or higher");
            }
            this.parallelConsumersPerType.put(type, parallelConsumers);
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
         * @param schemaOwnership {@link SchemaOwnership#COMPONENT} (default) creates the module's tables ({@code wf_instance_heads}, {@code wf_activity_leases}, {@code wf_instances}) when the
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

        /**
         * @param maxConcurrentActivities the most external and asynchronous attempts this application instance runs at
         *                                once, over every activity type; 256 by default. A claim finding no permit
         *                                queues its {@code RunActivity} again, see
         *                                {@link #setBackpressureDelay(Duration)}
         */
        public Builder setMaxConcurrentActivities(int maxConcurrentActivities) {
            if (maxConcurrentActivities < 1) {
                throw new IllegalArgumentException("maxConcurrentActivities must be 1 or higher");
            }
            this.maxConcurrentActivities = maxConcurrentActivities;
            return this;
        }

        /**
         * @param backpressureDelay how long a {@code RunActivity} that found no free permit waits before it is
         *                          delivered again; 500 ms by default. Doubled for the second wait and again for the
         *                          third, so a later wait lasts 4 times this delay
         */
        public Builder setBackpressureDelay(Duration backpressureDelay) {
            this.backpressureDelay = backpressureDelay;
            return this;
        }

        /**
         * @param workerId the worker recorded by {@code ActivityStarted} and in the lease row; the JVM's
         *                 {@code pid@host} by default
         */
        public Builder setWorkerId(String workerId) {
            this.workerId = workerId;
            return this;
        }

        /**
         * @param shutdownGracePeriod how long {@link #stop()} lets running external and asynchronous attempts finish
         *                            and record their results before it interrupts them (G45); an interrupted
         *                            attempt's result is not recorded, so it times out at its deadline. 30 s by
         *                            default; zero interrupts at once
         */
        public Builder setShutdownGracePeriod(Duration shutdownGracePeriod) {
            requireNonNull(shutdownGracePeriod, "No shutdownGracePeriod provided");
            if (shutdownGracePeriod.isNegative()) {
                throw new IllegalArgumentException("shutdownGracePeriod must not be negative");
            }
            this.shutdownGracePeriod = shutdownGracePeriod;
            return this;
        }

        /**
         * @param maxScheduledPerTransition how many new activities one transition may schedule (G49); 1000 by default.
         *                                  A transition above it throws {@link WorkflowLimitExceededException}: a
         *                                  queued one is dead-lettered on its first delivery by both
         *                                  {@code PostgresqlDurableQueues} and the shard-owned queues, unless the
         *                                  error handler of the {@link #setRedeliveryPolicy redelivery policy}
         *                                  answers {@code MessageDeliveryVerdict.RETRY} for it, as
         *                                  {@code alwaysRetryOn(...)} does for the types it lists
         *                                  ({@code alwaysRetry()} does not)
         */
        public Builder setMaxScheduledPerTransition(int maxScheduledPerTransition) {
            if (maxScheduledPerTransition < 1) {
                throw new IllegalArgumentException("maxScheduledPerTransition must be 1 or higher");
            }
            this.maxScheduledPerTransition = maxScheduledPerTransition;
            return this;
        }

        /**
         * @param maxPayloadBytes the largest workflow input, signal, activity request, activity result or workflow
         *                        result, in bytes serialized as JSON (G49); 256 KiB by default. A transition above it
         *                        throws {@link WorkflowLimitExceededException} (a queued one is dead-lettered as
         *                        {@link #setMaxScheduledPerTransition} describes); an activity result above it fails the step non-retryably; an
         *                        oversized {@link #completeActivity} result is thrown to the caller
         */
        public Builder setMaxPayloadBytes(int maxPayloadBytes) {
            if (maxPayloadBytes < 1) {
                throw new IllegalArgumentException("maxPayloadBytes must be 1 or higher");
            }
            this.maxPayloadBytes = maxPayloadBytes;
            return this;
        }

        /**
         * @param maxHistoryEvents the most entries one instance generation's history may hold (phase 8); 10 000 by
         *                         default. A transition that would grow the history past it throws
         *                         {@link WorkflowLimitExceededException}, whose message points to {@code continueAsNew};
         *                         a terminate is always allowed
         */
        public Builder setMaxHistoryEvents(int maxHistoryEvents) {
            if (maxHistoryEvents < 1) {
                throw new IllegalArgumentException("maxHistoryEvents must be 1 or higher");
            }
            this.maxHistoryEvents = maxHistoryEvents;
            return this;
        }

        /**
         * @param snapshotEvery how many history entries a transition loads at most past the latest snapshot before it
         *                      writes a new one (phase 8); 100 by default, 0 turns snapshots off. Only definitions whose
         *                      {@link WorkflowDefinition#snapshotState()} is true are snapshotted (every
         *                      {@code StepWorkflow})
         */
        public Builder setSnapshotEvery(int snapshotEvery) {
            if (snapshotEvery < 0) {
                throw new IllegalArgumentException("snapshotEvery must be 0 (off) or higher");
            }
            this.snapshotEvery = snapshotEvery;
            return this;
        }

        /**
         * When true, running instances of versions this deployment does not register only log a WARN at
         * {@link #start()} instead of refusing the start; their queue messages wait, re-queued with the
         * {@link #setRedeliveryPolicy redelivery policy}'s capped delays but never using up its redeliveries or
         * dead-lettering, until a deployment that registers the version takes them (G153), and they show as
         * {@code VERSION_MISSING}. Default false.
         */
        public Builder setAllowMissingVersions(boolean allowMissingVersions) {
            this.allowMissingVersions = allowMissingVersions;
            return this;
        }

        /**
         * The missing-version check of {@link #start()}, {@link #upgradeAll} and {@link #checkUpgradeAll} find the
         * instances in the table the view writes. With the view off here they see what another engine's view has
         * written; when no engine runs the view, the check can pass although instances run on a version that is not
         * registered, and the upgrades miss instances. {@link #start()} and {@link #upgradeAll} log a WARN when it is off.
         *
         * @param instancesView true (default) to start and stop the {@link WorkflowInstancesView} with the engine; false
         *                      when another instance of the application runs it or the view is not wanted
         */
        public Builder setInstancesView(boolean instancesView) {
            this.instancesView = instancesView;
            return this;
        }

        /**
         * @param eventLog the event log the instances view subscribes to; only needed when the event store is not an
         *                 {@link EventLogEventStore}, whose event log is used otherwise
         */
        public Builder setEventLog(dk.trustworks.essentials.components.eventlog.EventLog eventLog) {
            this.eventLog = eventLog;
            return this;
        }

        /**
         * @param meterRegistry the registry the engine's meters ({@link MicrometerWorkflowMeters}) are registered with;
         *                      {@code null} (default) installs none. {@code micrometer-core} is {@code provided}: the
         *                      application declares it
         */
        public Builder setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
            return this;
        }

        /**
         * @param instancesGaugeRefreshInterval how often the {@value MicrometerWorkflowMeters#INSTANCES_METRIC} gauge
         *                                      re-reads the instances view; default 30 seconds. A scrape never queries
         */
        public Builder setInstancesGaugeRefreshInterval(Duration instancesGaugeRefreshInterval) {
            this.instancesGaugeRefreshInterval = requireNonNull(instancesGaugeRefreshInterval, "No instancesGaugeRefreshInterval provided");
            return this;
        }

        /**
         * Decision G111: sign activity tokens. With keys, {@code ActivityContext.token()} returns a signed {@code wt2}
         * token (HMAC-SHA256 under the current key) and {@code completeActivity}/{@code failActivity} accept only a
         * token whose signature verifies under the current key or one of the previous keys; anything else is an
         * {@code IllegalArgumentException} that says only that the token was refused, and nothing is recorded.
         * {@code null} (default) signs nothing and accepts unsigned {@code wt1} tokens, as before. The Spring Boot
         * starter turns signing on by default from a property.
         *
         * @param activityTokenKeys the current key and any previous keys still verifying tokens signed before a rotation
         */
        public Builder setActivityTokenKeys(ActivityTokenKeys activityTokenKeys) {
            this.activityTokenKeys = activityTokenKeys;
            return this;
        }

        /**
         * Decision G112, mixed mode: with {@link #setActivityTokenKeys keys} configured, also accept unsigned
         * ({@code wt1}) tokens, so signing can be rolled out while tokens handed out before it are still in flight; a
         * signed token must still verify. New tokens are signed either way. Default false; without keys it has no
         * effect (every token is accepted).
         */
        public Builder setAcceptUnsignedTokens(boolean acceptUnsignedTokens) {
            this.acceptUnsignedTokens = acceptUnsignedTokens;
            return this;
        }

        /**
         * @param pageTransactions the page transactions of the instances view's projections; by default a
         *                         {@code UnitOfWorkPageTransactions} over the event store's unit-of-work factory, which
         *                         must then expose its Jdbi. The Spring Boot starter passes the event-log starter's
         *                         {@code PageTransactionSource} bean (a Spring-managed unit-of-work factory does not)
         */
        public Builder setPageTransactions(dk.trustworks.essentials.components.eventlog.PageTransactionSource pageTransactions) {
            this.pageTransactions = pageTransactions;
            return this;
        }

        public EventLogDurableWorkflows build() {
            return new EventLogDurableWorkflows(this);
        }
    }
}
