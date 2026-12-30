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

package dk.trustworks.essentials.components.workflows.api;

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.engine.UpgradeReplay;
import dk.trustworks.essentials.components.workflows.persistence.*;
import dk.trustworks.essentials.components.workflows.shadow.*;
import dk.trustworks.essentials.components.workflows.upgrade.WorkflowUpgrade;
import dk.trustworks.essentials.shared.security.*;
import org.slf4j.*;
import tools.jackson.databind.JsonNode;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * {@link DurableWorkflowsApi} over {@link DurableWorkflows} (writes, the history, shadow runs) and
 * {@link DurableWorkflowsQueries} (lists and counts from the instances view)
 */
public final class DefaultDurableWorkflowsApi implements DurableWorkflowsApi {
    /**
     * The largest page of instances listed, checked for an upgrade or upgraded, or of timeline entries returned, in one
     * call; a larger ask is clamped
     */
    public static final int MAX_PAGE_SIZE = 1_000;

    private static final Logger log = LoggerFactory.getLogger(DefaultDurableWorkflowsApi.class);

    private final EssentialsSecurityProvider securityProvider;
    private final DurableWorkflows           workflows;
    private final DurableWorkflowsQueries    queries;
    private final WorkflowRegistry           registry;
    private final WorkflowPayloadTypes       payloadTypes;

    public DefaultDurableWorkflowsApi(EssentialsSecurityProvider securityProvider, DurableWorkflows workflows, DurableWorkflowsQueries queries,
                                      WorkflowRegistry registry) {
        this(securityProvider, workflows, queries, registry, Set.of());
    }

    /**
     * @param additionalPayloadTypes types the admin API may also read as a signal or a stub result, beyond what the
     *                               registry declares ({@link WorkflowPayloadTypes})
     */
    public DefaultDurableWorkflowsApi(EssentialsSecurityProvider securityProvider, DurableWorkflows workflows, DurableWorkflowsQueries queries,
                                      WorkflowRegistry registry, Set<Class<?>> additionalPayloadTypes) {
        this.securityProvider = requireNonNull(securityProvider, "No securityProvider provided");
        this.workflows = requireNonNull(workflows, "No workflows provided");
        this.queries = requireNonNull(queries, "No queries provided");
        this.registry = requireNonNull(registry, "No registry provided");
        this.payloadTypes = new WorkflowPayloadTypes(registry, additionalPayloadTypes);
    }

    @Override
    public ApiWorkflowInstancesPage getInstances(Object principal, Optional<WorkflowName> type, Optional<Integer> version, Set<WorkflowInstanceStatus> statuses,
                                                 long offset, int limit) {
        reader(principal);
        requireNonNull(type, "No type provided");
        requireNonNull(version, "No version provided");
        requireNonNull(statuses, "No statuses provided");
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        var clamped = pageSize(limit);
        if (version.isPresent() && type.isEmpty()) {
            throw new IllegalArgumentException("A version filter needs a type");
        }
        var filter = WorkflowInstanceFilter.all();
        if (type.isPresent()) {
            filter = version.isPresent() ? filter.withType(WorkflowType.of(type.get().toString(), version.get())) : filter.withType(type.get());
        }
        if (!statuses.isEmpty()) {
            filter = filter.withStatuses(statuses);
        }
        var page = queries.list(filter.page(offset, clamped)).stream().map(ApiWorkflowInstance::from).toList();
        return new ApiWorkflowInstancesPage(page, queries.count(filter), offset, clamped);
    }

    @Override
    public Optional<ApiWorkflowInstanceDetail> getInstance(Object principal, WorkflowName type, WorkflowId id, Long offset, int limit) {
        reader(principal);
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        if (offset != null && offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        var clamped = pageSize(limit);
        var payloads = payloadReader(principal);
        return workflows.instanceHistory(type, id).map(instance -> detail(instance, offset, clamped, payloads, deadLetters(type, id, payloads)));
    }

    /** @param offset null for the last page of the timeline */
    private static ApiWorkflowInstanceDetail detail(WorkflowInstanceHistory instance, Long offset, int limit, boolean payloads, ApiWorkflowDeadLetters deadLetters) {
        var history = instance.history();
        var total = history.size();
        var pageOffset = offset == null ? Math.max(0, total - limit) : offset;
        var from = (int) Math.min(pageOffset, total);
        var to = Math.min(total, from + limit);
        return new ApiWorkflowInstanceDetail(ApiWorkflowInstance.from(instance.status()), timeline(history, from, to, payloads), total, pageOffset, limit,
                                             steps(history), deadLetters);
    }

    /**
     * @return null when the dead letters cannot be read: one dead letter whose stored payload no longer deserializes
     * fails the read of its queue, and must not make {@link #getInstance} fail. {@link #getInstances} does not read or
     * show dead letters
     */
    private ApiWorkflowDeadLetters deadLetters(WorkflowName type, WorkflowId id, boolean payloads) {
        try {
            return ApiWorkflowDeadLetters.from(workflows.deadLetters(type, id), payloads);
        } catch (RuntimeException e) {
            // The condition can last, so every read of an instance of the type would repeat the stack trace, and the message may hold payload values (G124)
            log.warn("Reading the dead letters of workflow {}/{} failed with {}; the instance is returned without them. The message and stack trace are logged at DEBUG",
                     type, id, e.getClass().getName());
            log.debug("Reading the dead letters of workflow {}/{} failed", type, id, e);
            return null;
        }
    }

    @Override
    public boolean signal(Object principal, WorkflowName type, WorkflowId id, ApiSignalRequest signal) {
        writer(principal);
        requireNonNull(type, "No type provided");
        requireNonNull(id, "No id provided");
        requireNonNull(signal, "No signal provided");
        var payload = read(signal.payload(), payloadTypes.signalType(type, signal.payloadType()), "signal");
        if (workflows.status(type, id).isEmpty()) {
            return false;
        }
        workflows.signal(type, id, payload);
        return true;
    }

    @Override
    public boolean cancel(Object principal, WorkflowName type, WorkflowId id, String reason) {
        writer(principal);
        if (workflows.status(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided")).isEmpty()) {
            return false;
        }
        workflows.cancel(type, id, reason == null ? "cancelled through the admin API" : reason);
        return true;
    }

    @Override
    public boolean terminate(Object principal, WorkflowName type, WorkflowId id, String reason) {
        writer(principal);
        if (workflows.status(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided")).isEmpty()) {
            return false;
        }
        workflows.terminate(type, id, reason == null ? "terminated through the admin API" : reason);
        return true;
    }

    @Override
    public boolean retryNow(Object principal, WorkflowName type, WorkflowId id) {
        writer(principal);
        var status = workflows.status(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided"));
        if (status.isEmpty()) {
            return false;
        }
        var current = status.get().status();
        if (current == WorkflowInstanceStatus.DIVERGED) {
            throw new IllegalArgumentException("Workflow " + type + "/" + id + " has diverged; resume it instead of retrying");
        }
        if (!DurableWorkflowsQueries.NOT_STOPPED.contains(current)) {
            throw new IllegalArgumentException("Workflow " + type + "/" + id + " has stopped (" + current + "); there is nothing to retry");
        }
        return workflows.resume(type, id);
    }

    @Override
    public boolean resumeDiverged(Object principal, WorkflowName type, WorkflowId id) {
        writer(principal);
        var status = workflows.status(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided"));
        if (status.isEmpty()) {
            return false;
        }
        if (status.get().status() != WorkflowInstanceStatus.DIVERGED) {
            throw new IllegalArgumentException("Workflow " + type + "/" + id + " is " + status.get().status() + ", not DIVERGED; only a diverged instance is resumed");
        }
        return workflows.resume(type, id);
    }

    @Override
    public Optional<ApiUpgradeResult> upgrade(Object principal, WorkflowName type, WorkflowId id, int toVersion) {
        writer(principal);
        if (workflows.status(requireNonNull(type, "No type provided"), requireNonNull(id, "No id provided")).isEmpty()) {
            return Optional.empty();
        }
        var upgraded = workflows.upgrade(type, id, toVersion);
        return Optional.of(new ApiUpgradeResult(upgraded.name().toString(), upgraded.version()));
    }

    @Override
    public ApiUpgradeAllResult upgradeAll(Object principal, WorkflowType from, int toVersion, WorkflowId startAfter, int limit) {
        writer(principal);
        requireNonNull(from, "No from provided");
        var summary = workflows.upgradeAll(from, toVersion, startAfter, pageSize(limit));
        var refused = new LinkedHashMap<String, String>();
        summary.refused().forEach((id, why) -> refused.put(id.toString(), why));
        return new ApiUpgradeAllResult(from.name().toString(), from.version(), toVersion,
                                       summary.upgradedCount(), summary.refusedCount(), summary.retryLaterCount(),
                                       summary.upgraded().stream().map(Object::toString).toList(), refused,
                                       summary.retryLater().stream().map(Object::toString).sorted().toList(),
                                       summary.continueAfter() == null ? null : summary.continueAfter().toString());
    }

    @Override
    public ApiUpgradeCheckResult checkUpgradeAll(Object principal, WorkflowType from, int toVersion, WorkflowId startAfter, int limit) {
        reader(principal);
        requireNonNull(from, "No from provided");
        var check = workflows.checkUpgradeAll(from, toVersion, startAfter, pageSize(limit));
        var wouldRefuse = new LinkedHashMap<String, String>();
        check.wouldRefuse().forEach((id, why) -> wouldRefuse.put(id.toString(), why));
        return new ApiUpgradeCheckResult(from.name().toString(), from.version(), toVersion,
                                         check.wouldUpgradeCount(), check.wouldRefuseCount(), check.retryLaterCount(),
                                         check.wouldUpgrade().stream().map(Object::toString).toList(), wouldRefuse,
                                         check.retryLater().stream().map(Object::toString).sorted().toList(),
                                         check.continueAfter() == null ? null : check.continueAfter().toString());
    }

    private static int pageSize(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        return Math.min(limit, MAX_PAGE_SIZE);
    }

    @Override
    public List<ApiRunningVersionCount> countRunningPerVersion(Object principal, Optional<WorkflowName> type) {
        reader(principal);
        requireNonNull(type, "No type provided");
        // Every registered version is listed, with 0 when nothing runs on it, so the page shows what an upgrade can
        // target before any instance exists and after they all stopped; a version only the store knows (VERSION_MISSING) is listed too
        var counts = new TreeMap<WorkflowType, Long>(Comparator.comparing((WorkflowType t) -> t.name().toString()).thenComparingInt(WorkflowType::version));
        registry.types().forEach(t -> counts.put(t, 0L));
        counts.putAll(queries.countRunningPerVersion());
        return counts.entrySet().stream()
                     .filter(e -> type.map(t -> t.equals(e.getKey().name())).orElse(true))
                     .map(e -> new ApiRunningVersionCount(e.getKey().name().toString(), e.getKey().version(), e.getValue()))
                     .toList();
    }

    @Override
    public List<ApiWorkflowUpgrade> getUpgrades(Object principal, Optional<WorkflowName> type) {
        reader(principal);
        requireNonNull(type, "No type provided");
        return registry.upgrades().stream()
                       .filter(u -> type.map(t -> t.equals(u.from().name())).orElse(true))
                       .sorted(Comparator.comparing((WorkflowUpgrade u) -> u.from().name().toString()).thenComparingInt(u -> u.from().version())
                                         .thenComparingInt(u -> u.to().version()))
                       .map(DefaultDurableWorkflowsApi::toApi)
                       .toList();
    }

    private static ApiWorkflowUpgrade toApi(WorkflowUpgrade upgrade) {
        var stepIds = upgrade.stepIds();
        var renamed = new LinkedHashMap<String, String>();
        new TreeMap<>(stepIds.renamed()).forEach((from, to) -> renamed.put(from.toString(), to.toString()));
        var payloads = upgrade.payloads();
        return new ApiWorkflowUpgrade(upgrade.from().name().toString(), upgrade.from().version(), upgrade.to().version(), upgrade.getClass().getName(), renamed,
                                      stepIds.dropped().stream().map(Object::toString).sorted().toList(),
                                      payloads.isNone() ? List.of() : payloads.describe());
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public ApiShadowResult shadow(Object principal, WorkflowName type, ApiShadowRequest request) {
        reader(principal);
        requireNonNull(type, "No type provided");
        requireNonNull(request, "No request provided");
        var mode = request.mode() == null ? "STRICT" : request.mode().trim().toUpperCase(Locale.ROOT);
        if (!mode.equals("STRICT") && !mode.equals("LENIENT")) {
            throw new IllegalArgumentException("mode must be STRICT or LENIENT, was '" + request.mode() + "'");
        }
        if (request.definitionClass() != null && request.version() != null) {
            throw new IllegalArgumentException("Give definitionClass or version, not both");
        }
        ShadowRun run;
        Integer upgradeFrom = null;
        if (request.workflowId() != null) {
            if (request.input() != null && !request.input().isNull()) {
                throw new IllegalArgumentException("A shadow of a live instance takes no input: it is recorded");
            }
            var id = WorkflowId.of(request.workflowId());
            Integer target = request.definitionClass() != null ? Integer.valueOf(registeredDefinition(type, request.definitionClass()).type().version()) : request.version();
            var recorded = target == null ? Optional.<WorkflowType>empty() : workflows.status(type, id).map(WorkflowStatus::type);
            if (recorded.isPresent() && recorded.get().version() != target && registry.upgrade(recorded.get(), target).isPresent()) {
                // preview the upgrade itself: renamed steps and converted payloads replay as they would after it
                run = workflows.shadowUpgrade(type, id, target);
                upgradeFrom = recorded.get().version();
            } else if (request.definitionClass() != null) {
                run = workflows.shadow((Class) registeredDefinition(type, request.definitionClass()).getClass(), id);
            } else if (request.version() != null) {
                run = workflows.shadow(type, id, request.version());
            } else {
                run = workflows.shadow(type, id);
            }
        } else {
            if (request.input() == null || request.input().isNull()) {
                throw new IllegalArgumentException("A shadow without a workflowId needs an input");
            }
            if (request.startingAt() != null) {
                throw new IllegalArgumentException("startingAt applies to a shadow of a live instance only");
            }
            WorkflowDefinition<?, ?> definition;
            if (request.definitionClass() != null) {
                definition = registeredDefinition(type, request.definitionClass());
            } else if (request.version() != null) {
                definition = registry.definition(WorkflowType.of(type.toString(), request.version()))
                                     .orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type + "' version " + request.version() + " is not registered"));
            } else {
                definition = registry.latest(type).orElseThrow(() -> new IllegalArgumentException("Workflow type '" + type + "' is not registered"));
            }
            var inputType = WorkflowPayloadTypes.inputType(definition)
                                                .orElseThrow(() -> new IllegalArgumentException("The input type of " + definition.getClass().getName() +
                                                                                                " cannot be resolved from its class"));
            run = ShadowRun.of(definition).input(read(request.input(), inputType, "input"));
        }
        for (var stub : Optional.ofNullable(request.stubs()).orElse(List.of())) {
            requireNonNull(stub, "A stub is null");
            Class requestType = payloadTypes.requestType(stub.requestType());
            if (stub.exceptionType() != null && (stub.failure() == null || stub.exceptionType().isBlank())) {
                throw new IllegalArgumentException("A stub's exceptionType needs a failure message and cannot be blank");
            }
            if (stub.failure() != null) {
                var failure = stub.failure();
                var exceptionType = stub.exceptionType();
                run.stub(requestType, r -> {
                    throw exceptionType == null ? new ShadowStubFailure(failure) : new StubFailure(exceptionType, failure);
                });
            } else {
                var result = read(stub.result(), payloadTypes.resultType(stub.resultType()), "stub result");
                run.stub(requestType, r -> result);
            }
        }
        for (var signal : Optional.ofNullable(request.signals()).orElse(List.of())) {
            requireNonNull(signal, "A signal is null");
            if (signal.after() == null || signal.after().isNegative()) {
                throw new IllegalArgumentException("A scripted signal needs an 'after' of zero or more");
            }
            run.signal(signal.after(), read(signal.payload(), payloadTypes.signalType(type, signal.payloadType()), "signal"));
        }
        if (request.startingAt() != null) {
            run.startingAt(request.startingAt());
        }
        run = mode.equals("STRICT") ? run.strict() : run.lenient();
        return result(run.run(), payloadReader(principal), upgradeFrom);
    }

    /**
     * The failure a stub with a {@code failure} message and no {@code exceptionType} answers with; its class name is the
     * recorded exception type
     */
    public static final class ShadowStubFailure extends RuntimeException {
        public ShadowStubFailure(String message) {
            super(message);
        }
    }

    static ApiShadowResult result(ShadowRunResult result) {
        return result(result, true, null);
    }

    /**
     * @param payloads           false redacts the result to null and every payload in the trace to {@code <redacted TypeName>}
     * @param upgradeFromVersion the version a previewed upgrade started from; null when the run previewed no upgrade
     */
    static ApiShadowResult result(ShadowRunResult result, boolean payloads, Integer upgradeFromVersion) {
        String outcome;
        String reason = null;
        String resultType = null;
        JsonNode value = null;
        switch (result.outcome()) {
            case ShadowOutcome.Completed c -> {
                outcome = "COMPLETED";
                resultType = c.result() == null ? null : c.result().getClass().getName();
                value = c.result() == null || !payloads ? null : WorkflowJson.toTree(c.result());
            }
            case ShadowOutcome.Failed f -> {
                outcome = "FAILED";
                reason = f.reason();
            }
            case ShadowOutcome.Waiting w -> outcome = "WAITING";
            case ShadowOutcome.Diverged d -> {
                outcome = "DIVERGED";
                reason = d.reason();
            }
            case ShadowOutcome.Terminated t -> {
                outcome = "TERMINATED";
                reason = t.reason();
            }
        }
        var trace = result.trace().stream()
                          .map(e -> new ApiShadowTraceEntry(e.at(), payloads ? String.valueOf(e.fact()) : redacted(e.fact()),
                                                            e.effects().stream().map(f -> payloads ? String.valueOf(f) : redacted(f)).toList()))
                          .toList();
        return new ApiShadowResult(outcome, reason, resultType, value, trace, result.unstubbed().stream().map(Object::toString).toList(), result.replayed(),
                                   upgradeFromVersion);
    }

    /** The fact's {@code toString} with every application payload replaced by its type name */
    private static String redacted(Fact fact) {
        return switch (fact) {
            case Fact.Started f -> "Started[input=" + redacted(f.input()) + "]";
            case Fact.ActivityCompleted f -> "ActivityCompleted[step=" + f.step() + ", result=" + redacted(f.result()) + "]";
            case Fact.SignalReceived f -> "SignalReceived[signal=" + redacted(f.signal()) + "]";
            case Fact.ActivityFailed f -> String.valueOf(f);
            case Fact.TimerFired f -> String.valueOf(f);
            case Fact.CancelRequested f -> String.valueOf(f);
            case Fact.Upgraded f -> String.valueOf(f);
        };
    }

    /** The effect's {@code toString} with every application payload replaced by its type name */
    private static String redacted(Effect effect) {
        return switch (effect) {
            case Effect.ScheduleActivity e -> "ScheduleActivity[step=" + e.step() + ", request=" + redacted(e.request()) + ", options=" + e.options() + "]";
            case Effect.Complete e -> "Complete[result=" + redacted(e.result()) + "]";
            case Effect.ContinueAsNew e -> "ContinueAsNew[input=" + redacted(e.input()) + "]";
            case Effect.StartTimer e -> String.valueOf(e);
            case Effect.CancelTimer e -> String.valueOf(e);
            case Effect.Fail e -> String.valueOf(e);
        };
    }

    private static String redacted(Object payload) {
        return payload == null ? "null" : "<redacted " + payload.getClass().getName() + ">";
    }

    private WorkflowDefinition<?, ?> registeredDefinition(WorkflowName type, String definitionClass) {
        return registry.types().stream().filter(t -> t.name().equals(type))
                       .map(t -> registry.definition(t).orElse(null))
                       .filter(d -> d != null && d.getClass().getName().equals(definitionClass))
                       .findFirst()
                       .orElseThrow(() -> new IllegalArgumentException("'" + definitionClass + "' is not a registered definition of workflow type '" + type + "'"));
    }

    private static Object read(JsonNode json, Class<?> type, String what) {
        if (json == null || json.isNull()) {
            throw new IllegalArgumentException("No " + what + " payload given");
        }
        try {
            return WorkflowJson.mapper().treeToValue(json, type);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("The " + what + " payload cannot be read as " + type.getName() + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------------------------------------ the history, readable

    /**
     * The entries from position {@code from} up to, but not including, {@code to}; nothing is built for the others
     *
     * @param payloads false keeps each entry's payload type name and leaves its payload JSON null, without serializing the
     *                 payload; the payload in the summary of an ignored fact is then written as {@code <redacted TypeName>}
     */
    static List<ApiTimelineEntry> timeline(List<HistoryEvent> history, int from, int to, boolean payloads) {
        var entries = new ArrayList<ApiTimelineEntry>(to - from);
        for (int i = from; i < to; i++) {
            var event = history.get(i);
            var name = event.getClass().getSimpleName();
            var summary = UpgradeReplay.describe(event);
            entries.add(switch (event) {
                case WorkflowStarted e -> entry(i, e.at(), "FACT", name, null, null, summary, e.input(), payloads);
                case ActivityCompleted e -> entry(i, e.at(), "FACT", name, e.step().toString(), null, summary, e.result(), payloads);
                case ActivityFailed e -> entry(i, e.at(), "FACT", name, e.step().toString(), null, summary + ": " + e.failure().message(), null, payloads);
                case TimerFired e -> entry(i, e.at(), "FACT", name, e.timer().toString(), null, summary, null, payloads);
                case SignalReceived e -> entry(i, e.at(), "FACT", name, null, null, summary, e.signal(), payloads);
                case CancelRequested e -> entry(i, e.at(), "FACT", name, null, null, summary + ": " + e.reason(), null, payloads);
                case ActivityScheduled e -> entry(i, e.at(), "EFFECT", name, e.step().toString(), null, "schedule step '" + e.step() + "' (" + e.activityType() + ")", e.request(), payloads);
                case TimerStarted e -> entry(i, e.at(), "EFFECT", name, e.timer().toString(), null, "start timer '" + e.timer() + "' due " + e.dueAt(), null, payloads);
                case TimerCancelled e -> entry(i, e.at(), "EFFECT", name, e.timer().toString(), null, summary, null, payloads);
                case WorkflowCompleted e -> entry(i, e.at(), "EFFECT", name, null, null, "completed", e.result(), payloads);
                case WorkflowFailed e -> entry(i, e.at(), e.byEngine() ? "ENGINE" : "EFFECT", name, null, null, "failed: " + e.reason(), null, payloads);
                case WorkflowContinuedAsNew e -> entry(i, e.at(), "EFFECT", name, null, null, "continued as generation " + e.nextGeneration(), e.input(), payloads);
                case ActivityStarted e -> entry(i, e.at(), "ENGINE", name, e.step().toString(), e.attempt(), "attempt " + e.attempt() + " claimed by " + e.worker(), null, payloads);
                case ActivityAttemptFailed e -> entry(i, e.at(), "ENGINE", name, e.step().toString(), e.attempt(),
                                                      "attempt " + e.attempt() + " failed: " + e.failure().message() + (e.nextAttempt() == null ? "" : "; next attempt " + e.nextAttempt()), null, payloads);
                case WorkflowTerminated e -> entry(i, e.at(), "ENGINE", name, null, null, "terminated: " + e.reason(), null, payloads);
                case WorkflowDiverged e -> entry(i, e.at(), "ENGINE", name, null, null, "diverged: " + e.reason(), null, payloads);
                case WorkflowUpgraded e -> entry(i, e.at(), "ENGINE", name, null, null, "upgraded from version " + e.from().version() + " to " + e.to().version() +
                                                                                     convertedSummary(e), e.payloads().isEmpty() ? null : e.payloads(), payloads);
                case UpgradeAnnounced e -> entry(i, e.at(), "FACT", name, null, null, summary, null, payloads);
                case WorkflowResumed e -> entry(i, e.at(), "ENGINE", name, null, null, "resumed: " + e.reason(), null, payloads);
                case FactIgnored e -> entry(i, e.at(), "ENGINE", name, null, null, "ignored " + (payloads ? e.fact() : redacted(e.fact())) + ": " + e.reason(), null, payloads);
            });
        }
        return entries;
    }

    private static ApiTimelineEntry entry(int position, java.time.Instant at, String kind, String event, String step, Integer attempt, String summary, Object payload,
                                          boolean payloads) {
        return new ApiTimelineEntry(position, at, kind, event, step, attempt, summary, payload == null ? null : payload.getClass().getName(),
                                    payload == null || !payloads ? null : WorkflowJson.toTree(payload));
    }

    /**
     * The steps of a history as stored. A {@code WorkflowUpgraded} moves each step to the id its step id map gives it,
     * so the attempts and the result recorded under the new id find it, and marks a step the map drops as
     * {@code DROPPED} (kept, under its old id, after the steps still in play).
     */
    static List<ApiWorkflowStep> steps(List<HistoryEvent> history) {
        record Step(String step, String scheduledAs, String activityType, String requestType, java.time.Instant scheduledAt, List<ApiStepAttempt> attempts,
                    String[] state) {
        }
        var steps = new LinkedHashMap<String, Step>();
        var dropped = new ArrayList<Step>();
        for (var event : history) {
            switch (event) {
                case ActivityScheduled e -> steps.put(e.step().toString(), new Step(e.step().toString(), null, e.activityType(),
                                                                                    e.request() == null ? null : e.request().getClass().getName(), e.at(),
                                                                                    new ArrayList<>(), new String[]{"OPEN"}));
                case WorkflowUpgraded e -> {
                    var moved = new LinkedHashMap<String, Step>();
                    for (var s : steps.values()) {
                        var mapped = e.stepIds().map(StepId.of(s.step()));
                        if (mapped.isEmpty()) {
                            if ("OPEN".equals(s.state()[0])) {
                                s.state()[0] = "DROPPED";
                            }
                            dropped.add(s);
                        } else {
                            var id = mapped.get().toString();
                            moved.put(id, id.equals(s.step()) ? s
                                                              : new Step(id, s.scheduledAs() != null ? s.scheduledAs() : s.step(), s.activityType(), s.requestType(),
                                                                         s.scheduledAt(), s.attempts(), s.state()));
                        }
                    }
                    steps = moved;
                }
                case ActivityStarted e -> Optional.ofNullable(steps.get(e.step().toString()))
                                                  .ifPresent(s -> attempt(s.attempts(), e.attempt(), new ApiStepAttempt(e.attempt(), e.at(), e.worker(), null, null, null)));
                case ActivityAttemptFailed e -> Optional.ofNullable(steps.get(e.step().toString())).ifPresent(s -> {
                    var started = find(s.attempts(), e.attempt());
                    attempt(s.attempts(), e.attempt(), new ApiStepAttempt(e.attempt(), started == null ? null : started.startedAt(), started == null ? null : started.worker(),
                                                                          "FAILED", e.failure().message(), e.nextAttempt()));
                });
                case ActivityCompleted e -> Optional.ofNullable(steps.get(e.step().toString())).ifPresent(s -> close(s.attempts(), "COMPLETED", null, s.state()));
                case ActivityFailed e -> Optional.ofNullable(steps.get(e.step().toString())).ifPresent(s -> close(s.attempts(), "FAILED", e.failure().message(), s.state()));
                default -> {
                }
            }
        }
        return java.util.stream.Stream.concat(steps.values().stream(), dropped.stream())
                                      .map(s -> new ApiWorkflowStep(s.step(), s.activityType(), s.requestType(), s.state()[0], s.scheduledAt(), List.copyOf(s.attempts()),
                                                                    s.scheduledAs()))
                                      .toList();
    }

    private static ApiStepAttempt find(List<ApiStepAttempt> attempts, int attempt) {
        return attempts.stream().filter(a -> a.attempt() == attempt).findFirst().orElse(null);
    }

    private static void attempt(List<ApiStepAttempt> attempts, int attempt, ApiStepAttempt value) {
        attempts.removeIf(a -> a.attempt() == attempt);
        attempts.add(value);
        attempts.sort(Comparator.comparingInt(ApiStepAttempt::attempt));
    }

    /** The step's result closes its last open attempt, or one after the failed ones when no claim was recorded */
    private static void close(List<ApiStepAttempt> attempts, String outcome, String error, String[] state) {
        state[0] = outcome;
        var last = attempts.isEmpty() ? null : attempts.getLast();
        if (last != null && last.outcome() == null) {
            attempts.set(attempts.size() - 1, new ApiStepAttempt(last.attempt(), last.startedAt(), last.worker(), outcome, error, null));
        } else {
            attempts.add(new ApiStepAttempt(last == null ? 1 : last.attempt() + 1, null, null, outcome, error, null));
        }
    }

    // ------------------------------------------------------------------------------------------------ roles

    private void reader(Object principal) {
        requireRole(principal, DurableWorkflowsRoles.WORKFLOW_READER);
    }

    private void writer(Object principal) {
        requireRole(principal, DurableWorkflowsRoles.WORKFLOW_WRITER);
    }

    /** Whether the caller may see application payloads, like the queues' {@code QUEUE_PAYLOAD_READER} */
    private boolean payloadReader(Object principal) {
        return securityProvider.isAllowed(principal, DurableWorkflowsRoles.WORKFLOW_PAYLOAD_READER)
                || securityProvider.isAllowed(principal, EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName());
    }

    private void requireRole(Object principal, String role) {
        requireNonNull(principal, "The principal cannot be null");
        var admin = EssentialsSecurityRoles.ESSENTIALS_ADMIN.getRoleName();
        if (securityProvider.isAllowed(principal, role) || securityProvider.isAllowed(principal, admin)) {
            return;
        }
        throw new EssentialsSecurityException("Unauthorized access required role is missing, expected '" + role + "," + admin + "'");
    }

    /** The converted values of an upgrade, by position, payload and type only; the values go in the entry's payload */
    private static String convertedSummary(WorkflowUpgraded upgraded) {
        if (upgraded.payloads().isEmpty()) {
            return "";
        }
        return "; converted " + upgraded.payloads().stream()
                                         .map(p -> "#" + p.order() + " " + p.field().name().toLowerCase(java.util.Locale.ROOT) + " to " + p.value().getClass().getName())
                                         .collect(java.util.stream.Collectors.joining(", "));
    }
}
