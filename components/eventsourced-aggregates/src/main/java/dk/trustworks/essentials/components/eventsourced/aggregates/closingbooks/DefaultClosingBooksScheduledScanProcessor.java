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

package dk.trustworks.essentials.components.eventsourced.aggregates.closingbooks;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.AggregateType;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.*;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Default implementation of the {@link ClosingBooksScheduledScanProcessor} interface.
 * This class is designed to handle the scheduled scanning of open generations of aggregates
 * in an event-sourced system and apply policies for closing books and opening new generations.
 *
 * @param <ID>        the type of the identifier for aggregate generations
 * @param <AGGREGATE> the type of the aggregate being processed
 */
public class DefaultClosingBooksScheduledScanProcessor<ID, AGGREGATE> implements ClosingBooksScheduledScanProcessor {
    private static final Logger log = LoggerFactory.getLogger(DefaultClosingBooksScheduledScanProcessor.class);

    /**
     * Default {@code scanRetryDelay}. Long enough that a permanently broken generation costs almost nothing, short
     * enough that a generation deferred because of a transient failure still rolls close to its boundary.
     */
    public static final Duration DEFAULT_SCAN_RETRY_DELAY = Duration.ofMinutes(5);

    private final AggregateType                                       aggregateType;
    private final ClosingBooksOpenGenerationRepository<ID>            generationRepository;
    private final ClosingBooksAggregateLoader<AGGREGATE>              aggregateLoader;
    private final ClosingBooksDecisionPolicy<ID, AGGREGATE>           policy;
    private final ClosingBooksCoordinator<ID>                         coordinator;
    private final ClosingBooksManagementMeasurementSupport            measurementSupport;
    private final Clock                                               clock;
    private final Duration                                            scanRetryDelay;
    /**
     * Set by the {@link Builder} only; {@code null} rolls only the generation row (see {@link ClosingBooksScanRollover}).
     */
    private volatile ClosingBooksScanRollover<ID, AGGREGATE>          scanRollover;
    private final java.util.concurrent.atomic.AtomicBoolean          warnedRowOnlyRollover = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Constructs a DefaultClosingBooksScheduledScanProcessor instance with the specified components.
     * This processor schedules and manages the scanning of closing book aggregates.
     *
     * @param aggregateType the type of aggregate being processed
     * @param generationRepository the repository responsible for accessing open generations of closing books
     * @param aggregateLoader the loader used to load the aggregate of a scanned generation; called under the generation lock, in the unit of work the decision and the rollover run in
     * @param policy the decision policy applied to the aggregates during processing
     * @param coordinator the coordinator responsible for managing the overall processing workflow
     */
    public DefaultClosingBooksScheduledScanProcessor(AggregateType aggregateType,
                                                     ClosingBooksOpenGenerationRepository<ID> generationRepository,
                                                     ClosingBooksAggregateLoader<AGGREGATE> aggregateLoader,
                                                     ClosingBooksDecisionPolicy<ID, AGGREGATE> policy,
                                                     ClosingBooksCoordinator<ID> coordinator) {
        this(aggregateType, generationRepository, aggregateLoader, policy, coordinator, Optional.empty());
    }

    /**
     * Constructs a DefaultClosingBooksScheduledScanProcessor instance with the specified components.
     * This processor schedules and manages the scanning of closing book aggregates.
     *
     * @param aggregateType the type of aggregate being processed
     * @param generationRepository the repository responsible for accessing open generations of closing books
     * @param aggregateLoader the loader used to load the aggregate of a scanned generation; called under the generation lock, in the unit of work the decision and the rollover run in
     * @param policy the decision policy applied to the aggregates during processing
     * @param coordinator the coordinator responsible for managing the overall processing workflow
     * @param meterRegistryOptional an optional registry used to track and measure processing metrics
     */
    DefaultClosingBooksScheduledScanProcessor(AggregateType aggregateType,
                                       ClosingBooksOpenGenerationRepository<ID> generationRepository,
                                       ClosingBooksAggregateLoader<AGGREGATE> aggregateLoader,
                                       ClosingBooksDecisionPolicy<ID, AGGREGATE> policy,
                                       ClosingBooksCoordinator<ID> coordinator,
                                       Optional<MeterRegistry> meterRegistryOptional) {
        this(aggregateType,
             generationRepository,
             aggregateLoader,
             policy,
             coordinator,
             meterRegistryOptional,
             Clock.systemUTC(),
             DEFAULT_SCAN_RETRY_DELAY);
    }

    /**
     * Constructs a DefaultClosingBooksScheduledScanProcessor instance with the specified components.
     *
     * @param aggregateType the type of aggregate being processed
     * @param generationRepository the repository responsible for accessing open generations of closing books
     * @param aggregateLoader the loader used to load the aggregate of a scanned generation; called under the generation lock, in the unit of work the decision and the rollover run in
     * @param policy the decision policy applied to the aggregates during processing
     * @param coordinator the coordinator responsible for managing the overall processing workflow
     * @param meterRegistryOptional an optional registry used to track and measure processing metrics
     * @param clock the clock used to derive the scan-eligibility cut-off and deferral deadlines
     * @param scanRetryDelay how long a generation the scan could not process is skipped for, so that one broken
     *                       generation costs one attempt per window instead of the whole batch on every poll
     */
    DefaultClosingBooksScheduledScanProcessor(AggregateType aggregateType,
                                                     ClosingBooksOpenGenerationRepository<ID> generationRepository,
                                                     ClosingBooksAggregateLoader<AGGREGATE> aggregateLoader,
                                                     ClosingBooksDecisionPolicy<ID, AGGREGATE> policy,
                                                     ClosingBooksCoordinator<ID> coordinator,
                                                     Optional<MeterRegistry> meterRegistryOptional,
                                                     Clock clock,
                                                     Duration scanRetryDelay) {
        this.aggregateType = requireNonNull(aggregateType, "No aggregateType provided");
        this.generationRepository = requireNonNull(generationRepository, "No generationRepository provided");
        this.aggregateLoader = requireNonNull(aggregateLoader, "No aggregateLoader provided");
        this.policy = requireNonNull(policy, "No policy provided");
        this.coordinator = requireNonNull(coordinator, "No coordinator provided");
        this.measurementSupport = new ClosingBooksManagementMeasurementSupport(requireNonNull(meterRegistryOptional, "No meterRegistryOptional provided"));
        this.clock = requireNonNull(clock, "No clock provided");
        this.scanRetryDelay = requireNonNull(scanRetryDelay, "No scanRetryDelay provided");
        if (scanRetryDelay.isNegative()) {
            throw new IllegalArgumentException("scanRetryDelay must be >= 0");
        }
    }

    @Override
    public AggregateType aggregateType() {
        return aggregateType;
    }

    @Override
    public int processNextBatch(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }

        var now = OffsetDateTime.now(clock);
        var openGenerations = measurementSupport.recordLoadOpenGenerations(aggregateType, batchSize,
                                                                           () -> generationRepository.loadOpenGenerations(aggregateType, batchSize, now));
        measurementSupport.recordLoadedBatchSize(aggregateType, openGenerations.size());
        int processedCount = 0;
        for (var generation : openGenerations) {
            try {
                // The coordinator loads the aggregate under the generation lock, in the unit of work the decision and
                // the rollover run in, and only while the generation read here is still the open one.
                var evaluation = new AtomicReference<ClosingBooksCoordinator.ScanEvaluation<ID>>();
                measurementSupport.recordProcessGeneration(aggregateType,
                                                           generation.generation(),
                                                           () -> evaluation.set(coordinator.evaluateScannedGeneration(generation, aggregateLoader, policy, scanRollover)));
                switch (evaluation.get().outcome()) {
                    case AGGREGATE_MISSING -> {
                        log.warn("Closing books scan skipped streamAggregateId '{}' for aggregateType '{}' because the aggregate could not be loaded — deferring it for {}",
                                 generation.streamAggregateId(),
                                 aggregateType,
                                 scanRetryDelay);
                        measurementSupport.incrementProcessOutcome(aggregateType, "aggregate_missing");
                        deferScan(generation, now);
                    }
                    case GENERATION_MOVED -> {
                        log.debug("Closing books scan left aggregateType '{}' logicalAggregateId '{}' alone: generation '{}' was rolled or closed after the scan read it",
                                  aggregateType,
                                  generation.logicalAggregateId(),
                                  generation.generation());
                        measurementSupport.incrementProcessOutcome(aggregateType, "generation_moved");
                        processedCount++;
                    }
                    case DECIDED -> {
                        recordDecision(generation, evaluation.get().generation());
                        processedCount++;
                    }
                }
            } catch (Exception e) {
                log.warn("Closing books scan failed for logicalAggregateId '{}' and aggregateType '{}' — deferring it for {}",
                         generation.logicalAggregateId(),
                         aggregateType,
                         scanRetryDelay,
                         e);
                measurementSupport.incrementProcessOutcome(aggregateType, "failed");
                deferScan(generation, now);
            }
        }
        return processedCount;
    }

    /**
     * Push a generation the scan could not process out of the next batches.
     * <p>
     * A batch is the oldest {@code batchSize} open generations, so without this a generation that keeps failing stays
     * at the head of every batch and starves every other aggregate of the same type. Deferring is best-effort: if it
     * fails the scan carries on, having lost only the protection for this one generation.
     */
    private void deferScan(AggregateGeneration<ID> generation, OffsetDateTime now) {
        try {
            generationRepository.deferScan(aggregateType,
                                           generation.logicalAggregateId(),
                                           now.plus(scanRetryDelay));
        } catch (Exception e) {
            log.warn("Could not defer the closing books scan of logicalAggregateId '{}' for aggregateType '{}'",
                     generation.logicalAggregateId(),
                     aggregateType,
                     e);
        }
    }

    private void recordDecision(AggregateGeneration<ID> generation,
                                AggregateGeneration<ID> resultingGeneration) {
        if (resultingGeneration.generation() > generation.generation()) {
            if (scanRollover == null && warnedRowOnlyRollover.compareAndSet(false, true)) {
                log.warn("Closing books scan rolled aggregateType '{}' without a ClosingBooksScanRollover: the next generation starts with an empty " +
                                 "stream - no closing event, no state carried forward, no period id. Set one on the scan processor's builder " +
                                 "(setScanRollover) to roll as on access. Logged once",
                         aggregateType);
            }
            log.info("Closing books scan rolled aggregateType '{}' logicalAggregateId '{}' from generation '{}' to '{}'",
                     aggregateType,
                     generation.logicalAggregateId(),
                     generation.generation(),
                     resultingGeneration.generation());
            measurementSupport.incrementProcessOutcome(aggregateType, "close_and_open_next");
        } else if (resultingGeneration.isClosed()) {
            log.info("Closing books scan closed aggregateType '{}' logicalAggregateId '{}' generation '{}'",
                     aggregateType,
                     generation.logicalAggregateId(),
                     generation.generation());
            measurementSupport.incrementProcessOutcome(aggregateType, "close_only");
        } else {
            measurementSupport.incrementProcessOutcome(aggregateType, "keep_open");
        }
    }

    /**
     * Creates a builder for a {@link DefaultClosingBooksScheduledScanProcessor}.
     *
     * @param <ID> the aggregate id type
     * @return a new builder
     */
    public static <ID, AGGREGATE> Builder<ID, AGGREGATE> builder() {
        return new Builder<>();
    }

    /**
     * Builder for {@link DefaultClosingBooksScheduledScanProcessor}, obtained from {@link #builder()}.
     * <p>
     * The previously-{@code Optional} constructor parameters are plain nullable fields here, each with a
     * plain-value setter and an {@code Optional} overload.
     */
    public static final class Builder<ID, AGGREGATE> {
        private AggregateType aggregateType;
        private ClosingBooksOpenGenerationRepository<ID> generationRepository;
        private ClosingBooksAggregateLoader<AGGREGATE> aggregateLoader;
        private ClosingBooksDecisionPolicy<ID, AGGREGATE> policy;
        private ClosingBooksCoordinator<ID> coordinator;
        private MeterRegistry meterRegistryOptional;
        private Clock clock = Clock.systemUTC();
        private Duration scanRetryDelay = DEFAULT_SCAN_RETRY_DELAY;
        private ClosingBooksScanRollover<ID, AGGREGATE> scanRollover;

        /**
         * How a scan rolls an aggregate on {@link ClosingBooksDecision#CLOSE_AND_OPEN_NEXT}: the application's own
         * rollover - its closing event and its next generation through its next-generation factory - as on access.
         * Without one a scan rolls only the generation row and the next generation starts empty (EF-1b).
         *
         * @param scanRollover optional
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setScanRollover(ClosingBooksScanRollover<ID, AGGREGATE> scanRollover) {
            this.scanRollover = scanRollover;
            return this;
        }

        /**
         * @param aggregateType required
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setAggregateType(AggregateType aggregateType) {
            this.aggregateType = aggregateType;
            return this;
        }

        /**
         * @param generationRepository required
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setGenerationRepository(ClosingBooksOpenGenerationRepository<ID> generationRepository) {
            this.generationRepository = generationRepository;
            return this;
        }

        /**
         * @param aggregateLoader required; called under the generation lock, in the unit of work the decision and the rollover run in, so a repository load inside it joins that unit of work. Report a missing
         *                        aggregate by returning {@code Optional.empty()} (e.g. via {@code tryLoad}), never by catching an exception from a nested
         *                        {@code withUnitOfWork}: that leaves the shared unit of work rollback-only (see {@link ClosingBooksAggregateLoader#load(String)})
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setAggregateLoader(ClosingBooksAggregateLoader<AGGREGATE> aggregateLoader) {
            this.aggregateLoader = aggregateLoader;
            return this;
        }

        /**
         * @param policy required
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setPolicy(ClosingBooksDecisionPolicy<ID, AGGREGATE> policy) {
            this.policy = policy;
            return this;
        }

        /**
         * @param coordinator required
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setCoordinator(ClosingBooksCoordinator<ID> coordinator) {
            this.coordinator = coordinator;
            return this;
        }

        /**
         * @param meterRegistryOptional optional — {@code null} selects the default
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setMeterRegistry(MeterRegistry meterRegistryOptional) {
            this.meterRegistryOptional = meterRegistryOptional;
            return this;
        }

        /**
         * {@code Optional} overload of {@link #setMeterRegistry}.
         *
         * @param meterRegistryOptional the value, or empty for the default
         * @return this builder
         */
        @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
        public Builder<ID, AGGREGATE> setMeterRegistry(Optional<MeterRegistry> meterRegistryOptional) {
            requireNonNull(meterRegistryOptional, "No meterRegistryOptional provided");
            return setMeterRegistry(meterRegistryOptional.orElse(null));
        }

        /**
         * @param clock optional; defaults to {@link Clock#systemUTC()}
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setClock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * @param scanRetryDelay optional; defaults to {@link #DEFAULT_SCAN_RETRY_DELAY}
         * @return this builder
         */
        public Builder<ID, AGGREGATE> setScanRetryDelay(Duration scanRetryDelay) {
            this.scanRetryDelay = scanRetryDelay;
            return this;
        }

        /**
         * @return the new {@link DefaultClosingBooksScheduledScanProcessor}
         */
        public DefaultClosingBooksScheduledScanProcessor<ID, AGGREGATE> build() {
            var processor = new DefaultClosingBooksScheduledScanProcessor<>(aggregateType,
                                                                                generationRepository,
                                                                                aggregateLoader,
                                                                                policy,
                                                                                coordinator,
                                                                                Optional.ofNullable(meterRegistryOptional),
                                                                                clock,
                                                                                scanRetryDelay);
            processor.scanRollover = scanRollover;
            return processor;
        }
    }

}
