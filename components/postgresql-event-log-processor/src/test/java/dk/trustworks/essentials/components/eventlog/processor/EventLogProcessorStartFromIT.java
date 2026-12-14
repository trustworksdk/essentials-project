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
package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.test_data.Added;
import dk.trustworks.essentials.components.foundation.Lifecycle;
import dk.trustworks.essentials.components.foundation.fencedlock.FencedLockManager;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.*;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchema;
import dk.trustworks.essentials.components.queue.shardowned.adapter.ShardOwnedDurableQueues;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The {@code startFrom()} hook of every processor base class: with {@link StartFrom#head()} a processor started against a
 * log that already holds events skips them and handles only the events appended after its first start; and a subscription
 * that already has a progress row keeps its position whatever the hook returns, so a processor first started with the
 * default ({@link StartFrom#beginning()}) and restarted with {@link StartFrom#head()} still handles every event behind
 * its position.
 */
class EventLogProcessorStartFromIT extends AbstractProcessorIT {
    private static final String NAME  = "start-from";
    private static final int    LATER = 1000;

    enum Kind {
        VIEW,
        REACTOR,
        INBOX,
        PARTITIONED
    }

    private PostgresqlDurableQueues                                 inboxQueues;
    private EventLogPartitionedViewProcessorIT.RegisteredMessageQueues shardOwnedQueues;
    private ShardOwnedDurableQueues                                 partitionedQueues;

    @AfterEach
    void stopQueues() {
        if (inboxQueues != null) {
            inboxQueues.stop();
        }
        if (partitionedQueues != null) {
            partitionedQueues.stop();
        }
        if (shardOwnedQueues != null) {
            shardOwnedQueues.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void head_skips_the_events_appended_before_the_first_start_and_handles_later_ones(Kind kind) throws Exception {
        appendEvents(-1);
        var processor = processor(kind, StartFrom.head());
        processor.start();
        try {
            var key = processor.key();
            awaitTrue("a progress row at the head", Duration.ofSeconds(20), () -> resumePoint(key) == EVENTS + 1);

            appendOne(ORDERS, "o-later", new Added("o-later", LATER));

            awaitTrue("the later event handled", Duration.ofSeconds(30), () -> processor.handled().contains(LATER));
            awaitTrue("caught up past the later event", Duration.ofSeconds(20), () -> resumePoint(key) > EVENTS + 1);
            assertThat(processor.handled()).as("only the event appended after the first start").containsExactly(LATER);
        } finally {
            processor.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void an_existing_progress_row_wins_over_head(Kind kind) throws Exception {
        var first = processor(kind, null);
        first.start();
        try {
            var key = first.key();
            awaitTrue("a progress row at the beginning of the empty log", Duration.ofSeconds(20), () -> resumePoint(key) == 1);
        } finally {
            first.stop();
        }

        appendEvents(-1);
        var restarted = processor(kind, StartFrom.head());
        restarted.start();
        try {
            awaitTrue("every event behind the stored position handled", Duration.ofSeconds(30), () -> restarted.handled().size() == EVENTS);
            awaitCaughtUp(restarted.key());
            assertThat(restarted.handled()).hasSize(EVENTS).contains(1, EVENTS);
        } finally {
            restarted.stop();
        }
    }

    /** A processor of {@code kind} named {@link #NAME} on {@link #ORDERS}; {@code startFrom} null keeps the base class's default */
    private Subject processor(Kind kind, StartFrom startFrom) throws SQLException {
        return switch (kind) {
            case VIEW -> new ViewSubject(new View(startFrom));
            case REACTOR -> new ReactorSubject(new Reactor(startFrom));
            case INBOX -> new InboxSubject(new Forwarding(startFrom, inboxes()));
            case PARTITIONED -> new PartitionedSubject(new Partitioned(startFrom, partitionedQueues()));
        };
    }

    private EventLogProcessorDependencies dependencies() {
        return new EventLogProcessorDependencies(eventLog, serializer, source(SourceKind.JDBI, Set.of()));
    }

    private Inboxes inboxes() {
        if (inboxQueues == null) {
            inboxQueues = PostgresqlDurableQueues.builder()
                                                 .setJsonSerializer(serializer)
                                                 .setMessageHandlingTimeout(Duration.ofSeconds(5))
                                                 .setUnitOfWorkFactory(unitOfWorkFactory)
                                                 .build();
            inboxQueues.start();
        }
        return Inboxes.durableQueueBasedInboxes(inboxQueues, mock(FencedLockManager.class));
    }

    private DurableQueues partitionedQueues() throws SQLException {
        if (partitionedQueues == null) {
            ShardOwnedSchema.recreate(pool);
            ShardOwnedSchema.registerQueue(pool, dk.trustworks.essentials.components.queue.shardowned.spi.QueueName.of(NAME + ":queue"), 2);
            shardOwnedQueues = new EventLogPartitionedViewProcessorIT.RegisteredMessageQueues(pool, "it-instance");
            partitionedQueues = ShardOwnedDurableQueues.builder()
                                                       .setQueues(shardOwnedQueues)
                                                       .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                                       .setUnitOfWorkFactory(unitOfWorkFactory)
                                                       .setDataSource(pool)
                                                       .build();
            partitionedQueues.start();
        }
        return partitionedQueues;
    }

    /** What the test needs of each base class: start, stop, the first subscription's key and the amounts handled */
    interface Subject extends Lifecycle {
        ProgressKey key();

        Set<Integer> handled();
    }

    class View extends EventLogViewProcessor {
        final Set<Integer>        handled = ConcurrentHashMap.newKeySet();
        private final StartFrom   startFrom;

        View(StartFrom startFrom) {
            super(NAME, List.of(ORDERS), dependencies());
            this.startFrom = startFrom;
        }

        @Override
        protected StartFrom startFrom() {
            return startFrom == null ? super.startFrom() : startFrom;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added added) {
            handled.add(added.amount());
        }
    }

    class Reactor extends EventLogReactor {
        final Set<Integer>      handled = ConcurrentHashMap.newKeySet();
        private final StartFrom startFrom;

        Reactor(StartFrom startFrom) {
            super(NAME, List.of(ORDERS), dependencies());
            this.startFrom = startFrom;
        }

        @Override
        protected StartFrom startFrom() {
            return startFrom == null ? super.startFrom() : startFrom;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added added) {
            handled.add(added.amount());
        }
    }

    class Forwarding extends EventLogInboxProcessor {
        final Set<Integer>      handled = ConcurrentHashMap.newKeySet();
        private final StartFrom startFrom;

        Forwarding(StartFrom startFrom, Inboxes inboxes) {
            super(NAME, List.of(ORDERS), dependencies(), inboxes, unitOfWorkFactory);
            this.startFrom = startFrom;
        }

        @Override
        protected StartFrom startFrom() {
            return startFrom == null ? super.startFrom() : startFrom;
        }

        /** PostgresqlDurableQueues keeps no key in order across instances; one test instance needs no fenced lock */
        @Override
        protected MessageConsumptionMode inboxMessageConsumptionMode() {
            return MessageConsumptionMode.GlobalCompetingConsumers;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added added) {
            handled.add(added.amount());
        }
    }

    class Partitioned extends EventLogPartitionedViewProcessor {
        final Set<Integer>      handled = ConcurrentHashMap.newKeySet();
        private final StartFrom startFrom;

        Partitioned(StartFrom startFrom, DurableQueues queues) {
            super(NAME, List.of(ORDERS), dependencies(), queues, unitOfWorkFactory);
            this.startFrom = startFrom;
        }

        @Override
        protected StartFrom startFrom() {
            return startFrom == null ? super.startFrom() : startFrom;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added added) {
            handled.add(added.amount());
        }
    }

    record ViewSubject(View processor) implements Subject {
        public void start() { processor.start(); }
        public void stop() { processor.stop(); }
        public boolean isStarted() { return processor.isStarted(); }
        public ProgressKey key() { return processor.projections().getFirst().key(); }
        public Set<Integer> handled() { return processor.handled; }
    }

    record ReactorSubject(Reactor processor) implements Subject {
        public void start() { processor.start(); }
        public void stop() { processor.stop(); }
        public boolean isStarted() { return processor.isStarted(); }
        public ProgressKey key() { return processor.reactors().getFirst().key(); }
        public Set<Integer> handled() { return processor.handled; }
    }

    record InboxSubject(Forwarding processor) implements Subject {
        public void start() { processor.start(); }
        public void stop() { processor.stop(); }
        public boolean isStarted() { return processor.isStarted(); }
        public ProgressKey key() { return processor.projections().getFirst().key(); }
        public Set<Integer> handled() { return processor.handled; }
    }

    record PartitionedSubject(Partitioned processor) implements Subject {
        public void start() { processor.start(); }
        public void stop() { processor.stop(); }
        public boolean isStarted() { return processor.isStarted(); }
        public ProgressKey key() { return processor.projections().getFirst().key(); }
        public Set<Integer> handled() { return processor.handled; }
    }
}
