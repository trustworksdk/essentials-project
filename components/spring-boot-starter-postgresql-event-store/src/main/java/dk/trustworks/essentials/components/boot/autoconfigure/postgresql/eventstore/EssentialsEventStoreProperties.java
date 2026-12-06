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

package dk.trustworks.essentials.components.boot.autoconfigure.postgresql.eventstore;

import dk.trustworks.essentials.components.boot.autoconfigure.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.snapshot.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.projection.AnnotationBasedInMemoryProjector;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.bus.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.cdc.CdcProperties;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.gap.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.SubscriptionStatisticsRegistry;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.*;

/**
 * Properties for the Postgresql EventStore<br>
 * <br>
 * <br>
 * <u><b>Security:</b></u><br>
 * If you in your own Spring Boot application choose to override the Beans defined by this starter,
 * then you need to check the component document to learn about the Security implications of each configuration.
 * <br>
 * Also see {@link EssentialsComponentsConfiguration} for security information related to common Essentials components.
 *
 * @see PostgresqlDurableSubscriptionRepository
 * @see SeparateTablePerAggregateTypePersistenceStrategy
 * @see SeparateTablePerAggregateTypeEventStreamConfigurationFactory
 * @see SeparateTablePerAggregateEventStreamConfiguration
 * @see EventStreamTableColumnNames
 * @see dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues
 * @see dk.trustworks.essentials.components.distributed.fencedlock.postgresql.PostgresqlFencedLockManager
 * @see dk.trustworks.essentials.components.distributed.fencedlock.postgresql.PostgresqlFencedLockStorage
 * @see dk.trustworks.essentials.components.foundation.postgresql.MultiTableChangeListener
 */
@Configuration
@ConfigurationProperties(prefix = "essentials.eventstore")
public class EssentialsEventStoreProperties {
    private       IdentifierColumnType                             identifierColumnType                   = IdentifierColumnType.TEXT;
    private       JSONColumnType                                   jsonColumnType                         = JSONColumnType.JSONB;
    private       boolean                                          useEventStreamGapHandler               = true;
    private       boolean                                          verboseTracing                         = false;
    private       boolean                                          tracingEnabled                         = true;
    private       boolean                                          addAnnotationBasedInMemoryProjector    = true;
    private       boolean                                          autoFlushAndPublishAfterAppendToStream = false;
    private       EssentialsComponentsProperties.MetricsProperties metrics                                = new EssentialsComponentsProperties.MetricsProperties();
    private final AggregateSnapshotProperties                      snapshots                              = new AggregateSnapshotProperties();
    private final AggregateClosingBooksProperties                  closingBooks                           = new AggregateClosingBooksProperties();
    private final AggregateArchiveProperties                       archives                               = new AggregateArchiveProperties();

    private final EventStoreSubscriptionManagerProperties subscriptionManager = new EventStoreSubscriptionManagerProperties();

    private final EventStoreSubscriptionMonitorProperties subscriptionMonitor = new EventStoreSubscriptionMonitorProperties();

    private final CdcProperties cdc = new CdcProperties();

    private final CausationProperties causation = new CausationProperties();

    /**
     * Whether the starter registers the {@code MicrometerTracingEventStoreInterceptor}, which adds the trace context to
     * the meta-data of every appended event (default {@code true}).
     * <p>
     * The interceptor is registered only when a Micrometer {@code Tracer}, {@code Propagator} and
     * {@code ObservationRegistry} bean are all present, as Spring Boot's tracing auto-configuration provides them.
     * Until 0.61.0 it was registered only with {@code management.tracing.enabled=true}, a property Spring Boot 4
     * replaced with {@code management.tracing.export.enabled} and no longer reads. Set this to {@code false} to keep
     * the interceptor out although tracing is present.
     *
     * @return whether the event store tracing interceptor is registered when tracing is present
     */
    public boolean isTracingEnabled() {
        return tracingEnabled;
    }

    /**
     * @param tracingEnabled whether the event store tracing interceptor is registered when tracing is present
     * @see #isTracingEnabled()
     */
    public void setTracingEnabled(boolean tracingEnabled) {
        this.tracingEnabled = tracingEnabled;
    }

    /**
     * Should the Tracing produces only include all operations or only top level operations (default false)
     *
     * @return Should the Tracing produces only include all operations or only top level operations
     */
    public boolean isVerboseTracing() {
        return verboseTracing;
    }

    /**
     * Should the Tracing produces only include all operations or only top level operations (default false)
     *
     * @param verboseTracing Should the Tracing produces only include all operations or only top level operations
     */
    public void setVerboseTracing(boolean verboseTracing) {
        this.verboseTracing = verboseTracing;
    }

    /**
     * The {@link IdentifierColumnType} used for all Aggregate-Ids
     *
     * @return The {@link IdentifierColumnType} used for all Aggregate-Ids
     */
    public IdentifierColumnType getIdentifierColumnType() {
        return identifierColumnType;
    }

    /**
     * The {@link IdentifierColumnType} used for all Aggregate-Ids
     *
     * @param identifierColumnType The {@link IdentifierColumnType} used for all Aggregate-Ids
     */
    public void setIdentifierColumnType(IdentifierColumnType identifierColumnType) {
        this.identifierColumnType = identifierColumnType;
    }

    /**
     * The {@link JSONColumnType} used for all JSON columns
     *
     * @return The {@link JSONColumnType} used for all JSON columns
     */
    public JSONColumnType getJsonColumnType() {
        return jsonColumnType;
    }

    /**
     * The {@link JSONColumnType} used for all JSON columns
     *
     * @param jsonColumnType The {@link JSONColumnType} used for all JSON columns
     */
    public void setJsonColumnType(JSONColumnType jsonColumnType) {
        this.jsonColumnType = jsonColumnType;
    }

    /**
     * Get the {@link EventStoreSubscriptionManager} properties
     *
     * @return the {@link EventStoreSubscriptionManager} properties
     */
    public EventStoreSubscriptionManagerProperties getSubscriptionManager() {
        return subscriptionManager;
    }

    /**
     * Should the {@link PostgresqlEventStore} use {@link PostgresqlEventStreamGapHandler} or the {@link NoEventStreamGapHandler}?
     *
     * @return Should the {@link PostgresqlEventStore} use {@link PostgresqlEventStreamGapHandler} or the {@link NoEventStreamGapHandler}?
     */
    public boolean isUseEventStreamGapHandler() {
        return useEventStreamGapHandler;
    }

    /**
     * Should the {@link PostgresqlEventStore} use {@link PostgresqlEventStreamGapHandler} or the {@link NoEventStreamGapHandler}?
     *
     * @param useEventStreamGapHandler Should the {@link PostgresqlEventStore} use {@link PostgresqlEventStreamGapHandler} or the {@link NoEventStreamGapHandler}?
     */
    public void setUseEventStreamGapHandler(boolean useEventStreamGapHandler) {
        this.useEventStreamGapHandler = useEventStreamGapHandler;
    }

    /**
     * Should the {@link AnnotationBasedInMemoryProjector} be automatically added to the {@link EventStore}? (default true)
     *
     * @return true if the {@link AnnotationBasedInMemoryProjector} should be automatically added to the {@link EventStore}
     */
    public boolean isAddAnnotationBasedInMemoryProjector() {
        return addAnnotationBasedInMemoryProjector;
    }

    /**
     * Should the {@link AnnotationBasedInMemoryProjector} be automatically added to the {@link EventStore}? (default true)
     *
     * @param addAnnotationBasedInMemoryProjector true if the {@link AnnotationBasedInMemoryProjector} should be automatically added to the {@link EventStore}
     */
    public void setAddAnnotationBasedInMemoryProjector(boolean addAnnotationBasedInMemoryProjector) {
        this.addAnnotationBasedInMemoryProjector = addAnnotationBasedInMemoryProjector;
    }

    /**
     * Should the {@link FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream} interceptor be automatically
     * added to the {@link EventStore}? (default false for backwards compatibility)
     * <p>
     * <b>Default behavior (when disabled):</b><br>
     * Events are published to the {@link EventStoreEventBus} at {@link CommitStage#BeforeCommit}
     * and {@link CommitStage#AfterCommit} only.
     * This means in-transaction subscribers receive events just before the transaction commits.
     * <p>
     * <b>When enabled:</b><br>
     * This interceptor <b>additionally</b> publishes {@link PersistedEvents} to the EventBus <b>immediately after</b>
     * each {@code appendToStream()} call completes, using {@link CommitStage#Flush}.
     * This enables in-transaction subscribers to react to events as soon as they are appended, rather than waiting
     * for the transaction to reach the commit phase.
     * <p>
     * <b>Use cases for enabling:</b>
     * <ul>
     *   <li>In-transaction projections that need events immediately after each append (not just at BeforeCommit)</li>
     *   <li>Saga coordination where you need to react to each append individually within the same transaction</li>
     *   <li>{@code subscribeToAggregateEventsInTransaction} receiving events at Flush stage for immediate processing</li>
     * </ul>
     * <p>
     * <b>YAML example:</b>
     * <pre>{@code
     * essentials:
     *   eventstore:
     *     auto-flush-and-publish-after-append-to-stream: true
     * }</pre>
     * <b>Properties example:</b>
     * <pre>{@code
     * essentials.eventstore.auto-flush-and-publish-after-append-to-stream=true
     * }</pre>
     *
     * @return true if the {@link FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream} interceptor should be added
     * @see FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream
     */
    public boolean isAutoFlushAndPublishAfterAppendToStream() {
        return autoFlushAndPublishAfterAppendToStream;
    }

    /**
     * Should the {@link FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream} interceptor be automatically
     * added to the {@link EventStore}? (default false for backwards compatibility)
     * <p>
     * <b>Default behavior (when disabled):</b><br>
     * Events are published to the {@link EventStoreEventBus} at {@link CommitStage#BeforeCommit}
     * and {@link CommitStage#AfterCommit} only.
     * This means in-transaction subscribers receive events just before the transaction commits.
     * <p>
     * <b>When enabled:</b><br>
     * This interceptor <b>additionally</b> publishes {@link PersistedEvents} to the EventBus <b>immediately after</b>
     * each {@code appendToStream()} call completes, using {@link CommitStage#Flush}.
     * This enables in-transaction subscribers to react to events as soon as they are appended, rather than waiting
     * for the transaction to reach the commit phase.
     * <p>
     * <b>Use cases for enabling:</b>
     * <ul>
     *   <li>In-transaction projections that need events immediately after each append (not just at BeforeCommit)</li>
     *   <li>Saga coordination where you need to react to each append individually within the same transaction</li>
     *   <li>{@code subscribeToAggregateEventsInTransaction} receiving events at Flush stage for immediate processing</li>
     * </ul>
     * <p>
     * <b>YAML example:</b>
     * <pre>{@code
     * essentials:
     *   eventstore:
     *     auto-flush-and-publish-after-append-to-stream: true
     * }</pre>
     * <b>Properties example:</b>
     * <pre>{@code
     * essentials.eventstore.auto-flush-and-publish-after-append-to-stream=true
     * }</pre>
     *
     * @param autoFlushAndPublishAfterAppendToStream true to add the interceptor
     * @see FlushAndPublishPersistedEventsToEventBusRightAfterAppendToStream
     */
    public void setAutoFlushAndPublishAfterAppendToStream(boolean autoFlushAndPublishAfterAppendToStream) {
        this.autoFlushAndPublishAfterAppendToStream = autoFlushAndPublishAfterAppendToStream;
    }

    /**
     * Get the {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.monitoring.EventStoreSubscriptionMonitorManager} properties
     *
     * @return the {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.monitoring.EventStoreSubscriptionMonitorManager} properties
     */
    public EventStoreSubscriptionMonitorProperties getSubscriptionMonitor() {
        return this.subscriptionMonitor;
    }

    /**
     * Retrieves the change data capture (CDC) properties associated with the event store.
     *
     * @return the {@link CdcProperties} that contains the CDC configuration.
     */
    // CdcProperties lives in postgresql-event-store, a dependency jar. spring-boot-configuration-processor only
    // descends into a nested type from outside this compilation when told to, so without this annotation not a single
    // essentials.eventstore.cdc.* property reaches META-INF/spring-configuration-metadata.json.
    @NestedConfigurationProperty
    public CdcProperties getCdc() {
        return cdc;
    }

    /**
     * Event causation: recording, on every persisted event, the id of the event that caused it
     *
     * @return the {@link CausationProperties}
     */
    public CausationProperties getCausation() {
        return causation;
    }

    /**
     * Configuration properties for essentials metrics collection and logging.
     * <p>
     * This configuration is used to enable and fine-tune metrics gathering and logging for the event store.
     * If the <code>enabled</code> property is
     * set to <code>false</code>, then no performance metrics will be collected or logged for that component.
     * <p>
     * <b>YAML example:</b>
     * <pre>{@code
     * essentials:
     *   event-store:
     *     metrics:
     *       enabled: true
     *       thresholds:
     *         debug: 25ms
     *         info: 200ms
     *         warn: 500ms
     *         error: 5000ms
     * }</pre>
     * <b>Properties example:</b>
     * <pre>{@code
     * essentials.event-store.metrics.enabled=true
     * essentials.event-store.metrics.thresholds.debug=25ms
     * essentials.event-store.metrics.thresholds.info=200ms
     * essentials.event-store.metrics.thresholds.warn=500ms
     * essentials.event-store.metrics.thresholds.error=5000ms
     * }</pre>
     * <p>
     * You can further control the log levels by adjusting the minimum log level for the respective loggers:
     * <table border="1">
     *     <tr><th>Metric</th><th>Logger Class</th></tr>
     *     <tr><td>essentials.event-store.metrics</td>
     *        <td>
     *            dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.interceptor.micrometer.RecordExecutionTimeEventStoreInterceptor<br>
     *            dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.micrometer.MeasurementEventStoreSubscriptionObserver
     *        </td>
     *     </tr>
     * </table>
     *
     * @return essentials metrics properties
     */
    public EssentialsComponentsProperties.MetricsProperties getMetrics() {
        return metrics;
    }

    public AggregateSnapshotProperties getSnapshots() {
        return snapshots;
    }

    public AggregateClosingBooksProperties getClosingBooks() {
        return closingBooks;
    }

    public AggregateArchiveProperties getArchives() {
        return archives;
    }

    /**
     * {@link EventStoreSubscriptionManager} properties
     */
    public static class EventStoreSubscriptionManagerProperties {
        private int                                              eventStorePollingBatchSize   = 10;
        private Duration                                         eventStorePollingInterval    = Duration.ofMillis(100);
        private Duration                                         maxEventStorePollingInterval = Duration.ofMillis(2000);
        private Duration                                         snapshotResumePointsEvery    = Duration.ofSeconds(1);
        private int                                              snapshotResumePointsAfterEvents = 0;
        private EssentialsComponentsProperties.MetricsProperties metrics                      = new EssentialsComponentsProperties.MetricsProperties();
        private final NotifyPollingProperties                    notifyPolling                = new NotifyPollingProperties();
        private final SubscriptionStatisticsProperties            statistics                   = new SubscriptionStatisticsProperties();
        private final SubscriptionErrorPolicyProperties           errorPolicy                  = new SubscriptionErrorPolicyProperties();

        /**
         * How many events should The {@link EventStore} maximum return when polling for events
         *
         * @return how many events should The {@link EventStore} maximum return when polling for events
         */
        public int getEventStorePollingBatchSize() {
            return eventStorePollingBatchSize;
        }

        /**
         * How many events should The {@link EventStore} maximum return when polling for events
         *
         * @param eventStorePollingBatchSize how many events should The {@link EventStore} maximum return when polling for events
         */
        public void setEventStorePollingBatchSize(int eventStorePollingBatchSize) {
            this.eventStorePollingBatchSize = eventStorePollingBatchSize;
        }

        /**
         * How often should the {@link EventStore} be polled for new events
         *
         * @return how often should the {@link EventStore} be polled for new events
         */
        public Duration getEventStorePollingInterval() {
            return eventStorePollingInterval;
        }

        /**
         * How often should the {@link EventStore} be polled for new events
         *
         * @param eventStorePollingInterval how often should the {@link EventStore} be polled for new events
         */
        public void setEventStorePollingInterval(Duration eventStorePollingInterval) {
            this.eventStorePollingInterval = eventStorePollingInterval;
        }

        /**
         * Retrieves the maximum interval at which the EventStore is polled for new events. Default is 2000 ms.<br>
         * Used as input to the {@link JitteredEventStorePollingOptimizer} configured with the default {@link EventStoreSubscriptionManager}
         *
         * @return the maximum polling interval for the EventStore
         */
        public Duration getMaxEventStorePollingInterval() {
            return maxEventStorePollingInterval;
        }

        /**
         * Sets the maximum interval at which the EventStore is polled for new events. Default is 2000 ms.<br>
         * Used as input to the {@link JitteredEventStorePollingOptimizer} configured with the default {@link EventStoreSubscriptionManager}
         *
         * @param maxEventStorePollingInterval the maximum polling interval for the EventStore
         */
        public void setMaxEventStorePollingInterval(Duration maxEventStorePollingInterval) {
            this.maxEventStorePollingInterval = maxEventStorePollingInterval;
        }

        /**
         * How often should active (for exclusive subscribers this means subscribers that have acquired a distributed lock) subscribers have their {@link SubscriptionResumePoint} saved
         *
         * @return how often should active (for exclusive subscribers this means subscribers that have acquired a distributed lock) subscribers have their {@link SubscriptionResumePoint} saved
         */
        public Duration getSnapshotResumePointsEvery() {
            return snapshotResumePointsEvery;
        }

        /**
         * How often should active (for exclusive subscribers this means subscribers that have acquired a distributed lock) subscribers have their {@link SubscriptionResumePoint} saved
         *
         * @param snapshotResumePointsEvery How often should active (for exclusive subscribers this means subscribers that have acquired a distributed lock) subscribers have their {@link SubscriptionResumePoint} saved
         *                                  - default: every 1 second. Only resume points that changed since the last save are written, so an
         *                                  idle subscriber costs nothing; the interval bounds how many already-handled events are redelivered
         *                                  after an ungraceful stop
         */
        public void setSnapshotResumePointsEvery(Duration snapshotResumePointsEvery) {
            this.snapshotResumePointsEvery = snapshotResumePointsEvery;
        }

        /**
         * Opt-in early save of a busy subscriber's {@link SubscriptionResumePoint} - {@code 0} (the default) means disabled
         *
         * @return the number of {@code GlobalEventOrder} positions a resume point may advance before it is saved ahead of the next
         * {@link #getSnapshotResumePointsEvery()} tick, or {@code 0} when disabled
         */
        public int getSnapshotResumePointsAfterEvents() {
            return snapshotResumePointsAfterEvents;
        }

        /**
         * Opt-in: also save an active subscriber's {@link SubscriptionResumePoint} as soon as it has advanced this many
         * {@code GlobalEventOrder} positions since it was last saved, instead of waiting for the next {@link #getSnapshotResumePointsEvery()} tick.
         * Bounds how many already-handled events are redelivered after an ungraceful stop by count as well as by time. The threshold is checked
         * in memory and only resume points past it are written, so idle or slow subscribers cost nothing extra
         *
         * @param snapshotResumePointsAfterEvents the threshold; {@code 0} (the default) disables the early save
         */
        public void setSnapshotResumePointsAfterEvents(int snapshotResumePointsAfterEvents) {
            this.snapshotResumePointsAfterEvents = snapshotResumePointsAfterEvents;
        }

        /**
         * Configure essentials event store subscription manager metrics
         * <p>
         * YAML example:
         * <pre>{@code
         * essentials:
         *   event-store:
         *     subscription-manager:
         *       metrics:
         *         enabled: true
         *         thresholds:
         *           debug: 25ms
         *           info: 200ms
         *           warn: 500ms
         *           error: 5000ms
         * }</pre>
         * <p>
         * Properties example:
         * <pre>{@code
         * essentials.event-store.subscription-manager.metrics.enabled=true
         * essentials.event-store.subscription-manager.metrics.thresholds.debug=25ms
         * essentials.event-store.subscription-manager.metrics.thresholds.info=200ms
         * essentials.event-store.subscription-manager.metrics.thresholds.warn=500ms
         * essentials.event-store.subscription-manager.metrics.thresholds.error=5000ms
         * }</pre>
         *
         * @return essentials event store subscription manager metrics
         */
        public EssentialsComponentsProperties.MetricsProperties getMetrics() {
            return metrics;
        }

        /**
         * Configuration for the S1 NOTIFY-driven polling wake-up feature — adds an
         * {@code AFTER INSERT} trigger on every event-stream table that fires
         * {@code pg_notify}, registers the table with the framework's
         * {@code MultiTableChangeListener}, and installs a NOTIFY-aware
         * {@code EventStorePollingOptimizer} so subscribers ramp their poll cadence to
         * the configured cap on quiet systems but wake immediately on writes.
         * <p>
         * See {@code docs/archive/subscription-improvements.md} (S1) for the full design including
         * trade-offs vs CDC INBOX, the operator decision tree, and the phase-2 path to
         * sub-10 ms reactive wake-up.
         */
        public NotifyPollingProperties getNotifyPolling() {
            return notifyPolling;
        }

        /**
         * Configuration of the in-memory per-subscription statistics that back the admin API's subscription
         * statistics endpoints.
         *
         * @return the subscription statistics configuration
         */
        public SubscriptionStatisticsProperties getStatistics() {
            return statistics;
        }

        /**
         * What the asynchronous event store subscriptions do when their event handler throws an exception that
         * isn't an I/O error (I/O errors are always retried). Default mode {@code RETRY_N_THEN_STOP} with auto-resume: the
         * event is retried, then the subscription stops at it and resumes by itself until the event succeeds - no event
         * is skipped and no subscription stays halted.
         *
         * @return the subscription error policy configuration
         * @see SubscriptionErrorPolicy
         */
        public SubscriptionErrorPolicyProperties getErrorPolicy() {
            return errorPolicy;
        }
    }

    /**
     * Properties for the {@link SubscriptionErrorPolicy} applied by the {@link EventStoreSubscriptionManager} to every
     * asynchronous subscription it creates.
     * <p>
     * Properties example:
     * <pre>{@code
     * essentials.eventstore.subscription-manager.error-policy.mode=retry-n-then-stop
     * essentials.eventstore.subscription-manager.error-policy.max-retries=5
     * essentials.eventstore.subscription-manager.error-policy.initial-backoff=100ms
     * essentials.eventstore.subscription-manager.error-policy.max-backoff=5s
     * essentials.eventstore.subscription-manager.error-policy.auto-resume.enabled=true
     * essentials.eventstore.subscription-manager.error-policy.auto-resume.initial-delay=10s
     * essentials.eventstore.subscription-manager.error-policy.auto-resume.max-delay=5m
     * essentials.eventstore.subscription-manager.error-policy.auto-resume.max-attempts=0
     * }</pre>
     */
    public static class SubscriptionErrorPolicyProperties {
        /**
         * What an asynchronous subscription does with an event whose handler failed with a non-I/O error (I/O errors are
         * always retried). RETRY_N_THEN_STOP (default): call the handler again up to max-retries times with backoff, then
         * stop at the event without advancing the resume point past it; the subscription resumes at it by itself (see
         * auto-resume) - no event is skipped, and a transient failure does not halt it. STOP: as RETRY_N_THEN_STOP, but on
         * the first failure. SKIP: log at ERROR, advance the resume point past the event and continue - the event is not
         * redelivered. RETRY_N_THEN_SKIP: call the handler again up to max-retries times with backoff, then skip.
         */
        private SubscriptionErrorPolicy.Mode mode           = SubscriptionErrorPolicy.Mode.RETRY_N_THEN_STOP;
        /**
         * How many times RETRY_N_THEN_SKIP and RETRY_N_THEN_STOP call the handler again after its first failure. Must be at
         * least 1. Ignored by the other modes.
         */
        private int                          maxRetries     = 3;
        /**
         * The wait before the first RETRY_N_THEN_SKIP or RETRY_N_THEN_STOP retry; each later retry doubles it, up to
         * max-backoff.
         */
        private Duration                     initialBackoff = Duration.ofMillis(100);
        /**
         * The longest wait between two RETRY_N_THEN_SKIP or RETRY_N_THEN_STOP retries.
         */
        private Duration                     maxBackoff     = Duration.ofSeconds(1);
        /**
         * Whether, and when, a subscription stopped by STOP or RETRY_N_THEN_STOP resumes by itself at the failed event.
         */
        private final AutoResumeProperties  autoResume     = new AutoResumeProperties();

        /**
         * What an asynchronous subscription does with an event whose handler failed with a non-I/O error. Default {@code RETRY_N_THEN_STOP}.
         * <ul>
         *     <li>{@code RETRY_N_THEN_STOP} - call the handler again up to {@code max-retries} times with backoff, then stop as {@code STOP}</li>
         *     <li>{@code STOP} - log at ERROR and stop handling events at the failed event, on its first failure, without advancing the
         *     resume point past it; the subscription continues at that event when it is resumed - by itself (see {@link #getAutoResume()}),
         *     or by hand (admin API, {@code EventStoreSubscription#resumeIfStoppedByErrorPolicy()}) - or started again (e.g. after a restart)</li>
         *     <li>{@code SKIP} - log at ERROR, advance the resume point past the event and continue. The event is not redelivered</li>
         *     <li>{@code RETRY_N_THEN_SKIP} - call the handler again up to {@code max-retries} times with backoff, then skip as {@code SKIP}</li>
         * </ul>
         *
         * @return the error policy mode
         */
        public SubscriptionErrorPolicy.Mode getMode() {
            return mode;
        }

        /**
         * @param mode the error policy mode
         */
        public void setMode(SubscriptionErrorPolicy.Mode mode) {
            this.mode = mode;
        }

        /**
         * How many times {@code RETRY_N_THEN_SKIP} and {@code RETRY_N_THEN_STOP} call the handler again after its first failure.
         * Must be {@code >= 1}. Default 3. Ignored by the other modes.
         *
         * @return the maximum number of retries
         */
        public int getMaxRetries() {
            return maxRetries;
        }

        /**
         * @param maxRetries how many times {@code RETRY_N_THEN_SKIP} and {@code RETRY_N_THEN_STOP} call the handler again after its first failure
         */
        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        /**
         * The wait before the first retry of a retrying mode; each later retry doubles it, up to {@code max-backoff}. Default 100 ms.
         *
         * @return the wait before the first retry
         */
        public Duration getInitialBackoff() {
            return initialBackoff;
        }

        /**
         * @param initialBackoff the wait before the first retry of a retrying mode
         */
        public void setInitialBackoff(Duration initialBackoff) {
            this.initialBackoff = initialBackoff;
        }

        /**
         * The longest wait between two retries of a retrying mode. Default 1 s.
         *
         * @return the longest wait between two retries
         */
        public Duration getMaxBackoff() {
            return maxBackoff;
        }

        /**
         * @param maxBackoff the longest wait between two retries of a retrying mode
         */
        public void setMaxBackoff(Duration maxBackoff) {
            this.maxBackoff = maxBackoff;
        }

        /**
         * Whether, and when, a subscription stopped by {@code STOP} or {@code RETRY_N_THEN_STOP} resumes by itself at the failed
         * event. Ignored by the other modes. Default: enabled, 10 s doubling up to 5 min, unlimited attempts.
         *
         * @return the auto-resume configuration
         * @see SubscriptionErrorPolicy.AutoResume
         */
        public AutoResumeProperties getAutoResume() {
            return autoResume;
        }

        /**
         * @return the {@link SubscriptionErrorPolicy} these properties describe
         */
        public SubscriptionErrorPolicy toSubscriptionErrorPolicy() {
            return new SubscriptionErrorPolicy(mode,
                                               mode.retries() ? maxRetries : 0,
                                               initialBackoff,
                                               maxBackoff,
                                               autoResume.toAutoResume());
        }
    }

    /**
     * Properties for {@link SubscriptionErrorPolicy.AutoResume}: how a subscription its error policy stopped resumes by
     * itself. Each resume at the same event waits twice as long as the one before, from {@code initial-delay} up to
     * {@code max-delay}; the count starts over when the subscription stops at another event. A stop is still reported
     * (log, observer, the {@code essentials.eventstore.subscription.stopped} gauge) every time.
     */
    public static class AutoResumeProperties {
        /**
         * Resume a stopped subscription by itself. false: it stays stopped until it is resumed by hand (admin API) or
         * started again.
         */
        private boolean  enabled      = true;
        /**
         * The wait before the first resume at an event; each later resume at the same event doubles it, up to max-delay.
         */
        private Duration initialDelay = Duration.ofSeconds(10);
        /**
         * The longest wait between two resumes.
         */
        private Duration maxDelay     = Duration.ofMinutes(5);
        /**
         * How many times the subscription is resumed at the same event before the next failure skips the event instead of
         * stopping (reported as essentials.eventstore.subscription.skipped_after_auto_resumes). 0 (default): unlimited -
         * keep resuming for as long as the event fails, never skip it. The count is kept in memory by the instance running
         * the subscription: a restart, a redeploy or a fenced-lock hand-over starts it over.
         */
        private int      maxAttempts  = 0;

        /**
         * Resume a stopped subscription by itself. Default true.
         *
         * @return true if a stopped subscription resumes by itself
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * @param enabled resume a stopped subscription by itself
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * The wait before the first resume at an event; each later resume at the same event doubles it, up to
         * {@code max-delay}. Default 10 s.
         *
         * @return the wait before the first resume
         */
        public Duration getInitialDelay() {
            return initialDelay;
        }

        /**
         * @param initialDelay the wait before the first resume at an event
         */
        public void setInitialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
        }

        /**
         * The longest wait between two resumes. Default 5 min.
         *
         * @return the longest wait between two resumes
         */
        public Duration getMaxDelay() {
            return maxDelay;
        }

        /**
         * @param maxDelay the longest wait between two resumes
         */
        public void setMaxDelay(Duration maxDelay) {
            this.maxDelay = maxDelay;
        }

        /**
         * How many times the subscription is resumed at the same event before the next failure skips the event instead of
         * stopping. Default 0: unlimited, never skip.
         *
         * @return the maximum number of resumes at one event, or 0 for unlimited
         */
        public int getMaxAttempts() {
            return maxAttempts;
        }

        /**
         * @param maxAttempts how many resumes at the same event before it is skipped; 0 for unlimited
         */
        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        /**
         * @return the {@link SubscriptionErrorPolicy.AutoResume} these properties describe
         */
        public SubscriptionErrorPolicy.AutoResume toAutoResume() {
            return new SubscriptionErrorPolicy.AutoResume(enabled, initialDelay, maxDelay, maxAttempts);
        }
    }

    /**
     * Properties for the in-memory per-subscription runtime statistics collected by
     * {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.StatisticsCollectingEventStoreSubscriptionObserver}
     * and exposed through
     * {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.api.EventStoreApi#findAllSubscriptionStatistics(Object)}.
     * <p>
     * Properties example:
     * <pre>{@code
     * essentials.event-store.subscription-manager.statistics.enabled=true
     * essentials.event-store.subscription-manager.statistics.max-tracked-subscriptions=1000
     * }</pre>
     */
    public static class SubscriptionStatisticsProperties {
        private boolean enabled                 = true;
        private int     maxTrackedSubscriptions = SubscriptionStatisticsRegistry.DEFAULT_MAX_TRACKED_SUBSCRIPTIONS;

        /**
         * Whether per-subscription runtime statistics are collected. Default is {@code true}.<br>
         * When {@code false} the statistics endpoints answer empty and the collecting observer is not wired.
         *
         * @return whether statistics are collected
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * @param enabled whether per-subscription runtime statistics are collected
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * The maximum number of subscriptions tracked concurrently - a backstop for applications that generate
         * subscriber ids dynamically. Default is
         * {@value dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.observability.SubscriptionStatisticsRegistry#DEFAULT_MAX_TRACKED_SUBSCRIPTIONS}.
         *
         * @return the maximum number of subscriptions tracked concurrently
         */
        public int getMaxTrackedSubscriptions() {
            return maxTrackedSubscriptions;
        }

        /**
         * @param maxTrackedSubscriptions the maximum number of subscriptions tracked concurrently
         */
        public void setMaxTrackedSubscriptions(int maxTrackedSubscriptions) {
            this.maxTrackedSubscriptions = maxTrackedSubscriptions;
        }
    }

    /**
     * Properties for the S1 NOTIFY-driven polling wake-up feature. Disabled by default
     * — the master switch makes the whole feature opt-in and the change non-breaking.
     */
    public static class NotifyPollingProperties {
        /**
         * Master switch. {@code false} (default) = framework behaves exactly as before:
         * no triggers installed, no notification listener registered for event-stream
         * tables, no NOTIFY-aware optimizer wired. Set {@code true} to enable.
         */
        private boolean  enabled            = false;

        /**
         * Backoff floor after a no-events poll. Also the value the optimizer resets to
         * on a NOTIFY-driven wake-up. Default 50 ms — short enough to keep follow-up
         * polls responsive when activity continues, long enough to avoid busy-spinning
         * a polling loop on a freshly-emptied inbox.
         */
        private Duration initialDelay       = Duration.ofMillis(50);

        /**
         * Backoff cap — the longest the optimizer will let the per-subscription delay
         * grow to on a sustained quiet period. Equals the worst-case live latency on a
         * fully-idle system (a NOTIFY arriving mid-sleep cannot interrupt the in-flight
         * sleep in Phase 1 — that's Phase 2). Default 1 s — balances DB-load savings
         * (higher cap = fewer queries) against worst-case latency on quiet systems.
         */
        private Duration maxDelay           = Duration.ofSeconds(1);

        /**
         * Exponential ramp factor between consecutive no-events polls. Default 2.0 →
         * 50 ms → 100 → 200 → … → 1 s in ~5 ramps. Must be {@code > 1.0}.
         */
        private double   backoffMultiplier  = 2.0d;

        /**
         * S2 interruptible wake-up. {@code false} (default) keeps the Phase 1 behaviour: a NOTIFY only shortens the
         * next wait, so on a quiet system the wake-up latency is up to {@code max-delay}. {@code true}: a NOTIFY ends the
         * wait between two polls at once, so {@code max-delay} bounds the query rate of a quiet subscription without
         * also being its wake-up latency, and a larger {@code max-delay} can be used. Early wake-ups are coalesced to at
         * most one per {@code initial-delay} per subscription. The wake-up latency is then bounded by
         * {@code essentials.multi-table-change-listener.polling-interval} (default 50 ms), the interval at which the
         * shared listener reads NOTIFYs; lowering it runs no extra SQL. When the listener re-establishes a lost LISTEN
         * connection, every waiting subscription polls at once, so the NOTIFYs lost meanwhile cost one extra poll, not
         * {@code max-delay}. A NOTIFY lost any other way (a bus dropping on overflow) still costs up to {@code max-delay},
         * so keep it an acceptable worst-case latency. Only applies when {@code enabled=true}.
         */
        private boolean  interruptibleWait  = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInitialDelay() {
            return initialDelay;
        }

        public void setInitialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
        }

        public Duration getMaxDelay() {
            return maxDelay;
        }

        public void setMaxDelay(Duration maxDelay) {
            this.maxDelay = maxDelay;
        }

        public double getBackoffMultiplier() {
            return backoffMultiplier;
        }

        public void setBackoffMultiplier(double backoffMultiplier) {
            this.backoffMultiplier = backoffMultiplier;
        }

        public boolean isInterruptibleWait() {
            return interruptibleWait;
        }

        public void setInterruptibleWait(boolean interruptibleWait) {
            this.interruptibleWait = interruptibleWait;
        }
    }

    /**
     * Event causation configuration.
     * <p>
     * When enabled, every event written in reaction to another event records that event's id as its
     * {@code caused_by_event_id}. The framework binds the cause at each event delivery site it owns, and the
     * {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.table_per_aggregate_type.CausationPersistableEventEnricher}
     * writes it. A cause a custom {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper}
     * sets itself is never overwritten.
     */
    public static class CausationProperties {
        private boolean enabled      = true;
        private boolean indexEnabled = false;

        /**
         * Is event causation recorded (default {@code true})
         *
         * @return Is event causation recorded
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * Record event causation. Set to {@code false} to restore the pre-causation behaviour, where
         * {@code caused_by_event_id} is only set by a custom {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper}
         *
         * @param enabled Record event causation
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * Is the caused-by-event-id index created on every event-stream table (default {@code false})
         *
         * @return Is the caused-by-event-id index enabled
         */
        public boolean isIndexEnabled() {
            return indexEnabled;
        }

        /**
         * Create a partial index on the caused-by-event-id column of every event-stream table, which
         * {@code EventStore.loadEventsCausedBy(EventId)} ("what did this event cause?") requires and refuses to run
         * without. Not needed for {@code EventStore.findEvent(EventId)} ("what caused this event?"), which uses the
         * event-id index.<br>
         * The index is created by the schema harness, in one transaction, so on a large existing table it blocks writes
         * while it builds: build it by hand with {@code CREATE INDEX CONCURRENTLY} first, using
         * {@code SeparateTablePerAggregateTypePersistenceStrategy.causationIndexStatement(...)} for the exact statement.
         * In {@code essentials.schema.mode=validate} enabling this adds a schema change that must be applied first.
         *
         * @param indexEnabled Create the caused-by-event-id index
         */
        public void setIndexEnabled(boolean indexEnabled) {
            this.indexEnabled = indexEnabled;
        }
    }

    public static class EventStoreSubscriptionMonitorProperties {
        private boolean  enabled  = true;
        private Duration interval = Duration.ofMinutes(1);

        /**
         * Is monitoring of event store subscribers enabled
         *
         * @return Is monitoring of event store subscribers enabled
         */
        public boolean isEnabled() {
            return this.enabled;
        }

        /**
         * Monitoring of event store subscribers using implementations of
         * {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.monitoring.EventStoreSubscriptionMonitor}
         *
         * @param enabled Monitoring of event store subscribers
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * Monitoring interval
         *
         * @param interval Monitoring interval
         */
        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        /**
         * The interval to execute the {@link dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.subscription.monitoring.EventStoreSubscriptionMonitor}s
         *
         * @return monitoring interval
         */
        public Duration getInterval() {
            return this.interval;
        }
    }

    public static class AggregateSnapshotProperties {
        private       boolean                                        enabled                  = false;
        private       String                                         snapshotTableName        = PostgresqlAggregateSnapshotRepository.DEFAULT_AGGREGATE_SNAPSHOTS_TABLE_NAME;
        private       SnapshotExecutionMode                          defaultMode              = SnapshotExecutionMode.SYNC;
        /**
         * How many events an aggregate may get ahead of its newest snapshot before a new one is added, for an aggregate
         * whose snapshot policy does not say ({@code @AggregateSnapshotPolicy} has its own default, 100). Default 1000;
         * 10 until 0.61.0, which added a snapshot - a serialization and an insert inside the command's transaction -
         * every tenth event.
         */
        private       int                                            defaultEveryNEvents      = 1000;
        private       SnapshotDeletionMode                           defaultDeletionMode      = SnapshotDeletionMode.DELETE_ALL_HISTORIC;
        private       int                                            defaultKeepLastSnapshots = 1;
        private       int                                            workerThreads            = 1;
        private final DurableSnapshotProperties                      durable                  = new DurableSnapshotProperties();
        private       Map<String, AggregateSnapshotPolicyProperties> aggregates               = new LinkedHashMap<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getSnapshotTableName() {
            return snapshotTableName;
        }

        public void setSnapshotTableName(String snapshotTableName) {
            this.snapshotTableName = snapshotTableName;
        }

        public SnapshotExecutionMode getDefaultMode() {
            return defaultMode;
        }

        public void setDefaultMode(SnapshotExecutionMode defaultMode) {
            this.defaultMode = defaultMode;
        }

        public int getDefaultEveryNEvents() {
            return defaultEveryNEvents;
        }

        public void setDefaultEveryNEvents(int defaultEveryNEvents) {
            this.defaultEveryNEvents = defaultEveryNEvents;
        }

        public SnapshotDeletionMode getDefaultDeletionMode() {
            return defaultDeletionMode;
        }

        public void setDefaultDeletionMode(SnapshotDeletionMode defaultDeletionMode) {
            this.defaultDeletionMode = defaultDeletionMode;
        }

        public int getDefaultKeepLastSnapshots() {
            return defaultKeepLastSnapshots;
        }

        public void setDefaultKeepLastSnapshots(int defaultKeepLastSnapshots) {
            this.defaultKeepLastSnapshots = defaultKeepLastSnapshots;
        }

        /** Number of worker threads in the {@link SnapshotExecutionMode#ASYNC_IN_MEMORY} executor pool. */
        public int getWorkerThreads() {
            return workerThreads;
        }

        public void setWorkerThreads(int workerThreads) {
            this.workerThreads = workerThreads;
        }

        public DurableSnapshotProperties getDurable() {
            return durable;
        }

        public Map<String, AggregateSnapshotPolicyProperties> getAggregates() {
            return aggregates;
        }

        public void setAggregates(Map<String, AggregateSnapshotPolicyProperties> aggregates) {
            this.aggregates = aggregates;
        }
    }

    public static class DurableSnapshotProperties {
        private boolean  enabled       = true;
        private String   jobTableName  = PostgresqlAggregateSnapshotJobRepository.DEFAULT_TABLE_NAME;
        private Duration pollInterval      = Duration.ofSeconds(1);
        private int      batchSize         = 25;
        private int      workerThreads     = 2;
        private int      maxRetries        = 3;
        private Duration retryDelay        = Duration.ofSeconds(5);
        private Duration processingTimeout = Duration.ofMinutes(5);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getJobTableName() {
            return jobTableName;
        }

        public void setJobTableName(String jobTableName) {
            this.jobTableName = jobTableName;
        }

        public Duration getPollInterval() {
            return pollInterval;
        }

        public void setPollInterval(Duration pollInterval) {
            this.pollInterval = pollInterval;
        }

        public int getBatchSize() {
            return batchSize;
        }

        public void setBatchSize(int batchSize) {
            this.batchSize = batchSize;
        }

        public int getWorkerThreads() {
            return workerThreads;
        }

        public void setWorkerThreads(int workerThreads) {
            this.workerThreads = workerThreads;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        public Duration getRetryDelay() {
            return retryDelay;
        }

        public void setRetryDelay(Duration retryDelay) {
            this.retryDelay = retryDelay;
        }

        public Duration getProcessingTimeout() {
            return processingTimeout;
        }

        public void setProcessingTimeout(Duration processingTimeout) {
            this.processingTimeout = processingTimeout;
        }
    }

    public static class AggregateSnapshotPolicyProperties {
        private Boolean               enabled;
        private SnapshotExecutionMode mode;
        private Integer               everyNEvents;
        private SnapshotDeletionMode  deletionMode;
        private Integer               keepLastSnapshots;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public SnapshotExecutionMode getMode() {
            return mode;
        }

        public void setMode(SnapshotExecutionMode mode) {
            this.mode = mode;
        }

        public Integer getEveryNEvents() {
            return everyNEvents;
        }

        public void setEveryNEvents(Integer everyNEvents) {
            this.everyNEvents = everyNEvents;
        }

        public SnapshotDeletionMode getDeletionMode() {
            return deletionMode;
        }

        public void setDeletionMode(SnapshotDeletionMode deletionMode) {
            this.deletionMode = deletionMode;
        }

        public Integer getKeepLastSnapshots() {
            return keepLastSnapshots;
        }

        public void setKeepLastSnapshots(Integer keepLastSnapshots) {
            this.keepLastSnapshots = keepLastSnapshots;
        }
    }

    public static class AggregateClosingBooksProperties {
        private boolean                                            enabled            = false;
        private ClosingBooksTriggerMode                            defaultTriggerMode = ClosingBooksTriggerMode.ON_ACCESS;
        private ClosingBooksDefaultPolicyType                      defaultPolicy      = ClosingBooksDefaultPolicyType.UNSPECIFIED;
        private Long                                               eventThreshold;
        private ClosingBooksTimeBoundary                           timeBoundary       = ClosingBooksTimeBoundary.NONE;
        private String                                             zoneId             = "UTC";
        private Integer                                            intervalDays;
        private boolean                                            periodIdProvidedExternally = false;
        private ClosingBooksPeriodSource                           periodSource       = ClosingBooksPeriodSource.CLOCK;
        private Map<String, AggregateClosingBooksPolicyProperties> aggregates         = new LinkedHashMap<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public ClosingBooksTriggerMode getDefaultTriggerMode() {
            return defaultTriggerMode;
        }

        public void setDefaultTriggerMode(ClosingBooksTriggerMode defaultTriggerMode) {
            this.defaultTriggerMode = defaultTriggerMode;
        }

        public ClosingBooksDefaultPolicyType getDefaultPolicy() {
            return defaultPolicy;
        }

        public void setDefaultPolicy(ClosingBooksDefaultPolicyType defaultPolicy) {
            this.defaultPolicy = defaultPolicy;
        }

        public Long getEventThreshold() {
            return eventThreshold;
        }

        public void setEventThreshold(Long eventThreshold) {
            this.eventThreshold = eventThreshold;
        }

        public ClosingBooksTimeBoundary getTimeBoundary() {
            return timeBoundary;
        }

        public void setTimeBoundary(ClosingBooksTimeBoundary timeBoundary) {
            this.timeBoundary = timeBoundary;
        }

        public String getZoneId() {
            return zoneId;
        }

        public void setZoneId(String zoneId) {
            this.zoneId = zoneId;
        }

        public Integer getIntervalDays() {
            return intervalDays;
        }

        /**
         * Where an {@code END_OF_DAY} time boundary takes its days from: {@code CLOCK} (calendar days in
         * {@code zone-id}, the default) or {@code BUSINESS_CALENDAR} (the business days of the
         * {@code ClosingBooksBusinessCalendar} the application hands to its {@code BuiltInClosingBooksPolicyEvaluator};
         * requires {@code time-boundary: END_OF_DAY}).
         */
        public ClosingBooksPeriodSource getPeriodSource() {
            return periodSource;
        }

        public void setPeriodSource(ClosingBooksPeriodSource periodSource) {
            this.periodSource = periodSource;
        }

        public void setIntervalDays(Integer intervalDays) {
            this.intervalDays = intervalDays;
        }

        /**
         * Whether aggregates supply their closing-books period id outside of the {@link HasClosingBooksPeriodId}
         * contract - i.e. by passing a custom {@code currentPeriodIdProvider} to
         * {@link dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks.BuiltInClosingBooksPolicyEvaluator}.
         * <p>
         * When {@code false} (the default) a time-boundary closing-books policy on an aggregate that does not implement
         * {@link HasClosingBooksPeriodId} fails fast at startup.
         *
         * @return {@code true} if the period id is provided externally
         */
        public boolean isPeriodIdProvidedExternally() {
            return periodIdProvidedExternally;
        }

        public void setPeriodIdProvidedExternally(boolean periodIdProvidedExternally) {
            this.periodIdProvidedExternally = periodIdProvidedExternally;
        }

        public Map<String, AggregateClosingBooksPolicyProperties> getAggregates() {
            return aggregates;
        }

        public void setAggregates(Map<String, AggregateClosingBooksPolicyProperties> aggregates) {
            this.aggregates = aggregates;
        }
    }

    public static class AggregateClosingBooksPolicyProperties {
        private Boolean                       enabled;
        private ClosingBooksTriggerMode       triggerMode;
        private ClosingBooksDefaultPolicyType defaultPolicy;
        private Long                          eventThreshold;
        private ClosingBooksTimeBoundary      timeBoundary;
        private String                        zoneId;
        private Integer                       intervalDays;
        private Boolean                       periodIdProvidedExternally;
        private ClosingBooksPeriodSource      periodSource;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public ClosingBooksTriggerMode getTriggerMode() {
            return triggerMode;
        }

        public void setTriggerMode(ClosingBooksTriggerMode triggerMode) {
            this.triggerMode = triggerMode;
        }

        public ClosingBooksDefaultPolicyType getDefaultPolicy() {
            return defaultPolicy;
        }

        public void setDefaultPolicy(ClosingBooksDefaultPolicyType defaultPolicy) {
            this.defaultPolicy = defaultPolicy;
        }

        public Long getEventThreshold() {
            return eventThreshold;
        }

        public void setEventThreshold(Long eventThreshold) {
            this.eventThreshold = eventThreshold;
        }

        public ClosingBooksTimeBoundary getTimeBoundary() {
            return timeBoundary;
        }

        public void setTimeBoundary(ClosingBooksTimeBoundary timeBoundary) {
            this.timeBoundary = timeBoundary;
        }

        public String getZoneId() {
            return zoneId;
        }

        public void setZoneId(String zoneId) {
            this.zoneId = zoneId;
        }

        public Integer getIntervalDays() {
            return intervalDays;
        }

        /**
         * Where an {@code END_OF_DAY} time boundary takes its days from: {@code CLOCK} (calendar days in
         * {@code zone-id}, the default when neither this nor the global {@code period-source} is set) or {@code BUSINESS_CALENDAR} (the business days of the
         * {@code ClosingBooksBusinessCalendar} the application hands to its {@code BuiltInClosingBooksPolicyEvaluator};
         * requires {@code time-boundary: END_OF_DAY}).
         */
        public ClosingBooksPeriodSource getPeriodSource() {
            return periodSource;
        }

        public void setPeriodSource(ClosingBooksPeriodSource periodSource) {
            this.periodSource = periodSource;
        }

        public void setIntervalDays(Integer intervalDays) {
            this.intervalDays = intervalDays;
        }

        /**
         * Per-{@code AggregateType} override of
         * {@link AggregateClosingBooksProperties#isPeriodIdProvidedExternally()}.
         *
         * @return {@code true} if the period id is provided externally, {@code null} to inherit the global value
         */
        public Boolean getPeriodIdProvidedExternally() {
            return periodIdProvidedExternally;
        }

        public void setPeriodIdProvidedExternally(Boolean periodIdProvidedExternally) {
            this.periodIdProvidedExternally = periodIdProvidedExternally;
        }
    }

    public static class AggregateArchiveProperties {
        private boolean enabled = false;
        private String filesystemRootDirectory = System.getProperty("java.io.tmpdir") + "/essentials-aggregate-archives";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getFilesystemRootDirectory() {
            return filesystemRootDirectory;
        }

        public void setFilesystemRootDirectory(String filesystemRootDirectory) {
            this.filesystemRootDirectory = filesystemRootDirectory;
        }
    }
}
