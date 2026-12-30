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
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.fencedlock.FencedLockManager;
import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.eip.store_and_forward.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.components.queue.shardowned.ShardOwnedSchema;
import dk.trustworks.essentials.components.queue.shardowned.adapter.ShardOwnedDurableQueues;
import org.junit.jupiter.api.*;

import java.lang.reflect.*;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * {@link EventLogInboxProcessor} on {@link PostgresqlDurableQueues} sharing the page's JDBI unit
 * of work factory: every event forwarded exactly once even when a page fails after an enqueue and is redelivered - with a
 * must-fail arm that enqueues outside the page transaction - and the payload filter, the forwarded metadata and the
 * cause bound in the handler, an unregistered aggregate type registered at start, a stop and restart. On
 * {@link ShardOwnedDurableQueues}, which keep an ordered message unique per key and order: two aggregate types sharing an id.
 */
class EventLogInboxProcessorIT extends AbstractProcessorIT {
    private static final long   X        = 37;
    private static final String INVOICES = "Invoices";

    private PostgresqlDurableQueues durableQueues;

    /** A payload no handler takes */
    record Noted(String note) {
    }

    @BeforeEach
    void setUpQueues() {
        durableQueues = PostgresqlDurableQueues.builder()
                                               .setJsonSerializer(serializer)
                                               .setMessageHandlingTimeout(Duration.ofSeconds(5))
                                               .setUnitOfWorkFactory(unitOfWorkFactory)
                                               .build();
        durableQueues.start();
    }

    @AfterEach
    void stopQueues() {
        if (durableQueues != null) {
            durableQueues.stop();
        }
    }

    /** Counts each handled amount (= global order of an {@link #appendEvents(long)} event) and records what it saw */
    class Forwarding extends EventLogInboxProcessor {
        final Map<Integer, Integer>       handled  = new ConcurrentHashMap<>();
        final Map<Integer, String>        causedBy = new ConcurrentHashMap<>();
        final Map<Integer, MessageMetaData> metaData = new ConcurrentHashMap<>();
        final Map<Integer, String>        keys     = new ConcurrentHashMap<>();
        /** Counted down by the first handler call */
        final CountDownLatch              entered  = new CountDownLatch(1);
        /** Holds every handler call until it reaches zero; open unless a test replaces it before the start */
        volatile CountDownLatch           release  = new CountDownLatch(0);

        Forwarding(List<String> aggregateTypes, Inboxes inboxes, Set<ProcessorMutant> mutants) {
            this(aggregateTypes, inboxes, source(SourceKind.JDBI, Set.of()), mutants);
        }

        Forwarding(List<String> aggregateTypes, Inboxes inboxes, PageTransactionSource pages, Set<ProcessorMutant> mutants) {
            super("forwarding", aggregateTypes, new EventLogProcessorDependencies(eventLog, serializer, pages), inboxes, unitOfWorkFactory);
            seams(AbstractProcessorIT.seams(mutants, Set.of()));
        }

        /** PostgresqlDurableQueues keeps no key in order across instances; one test instance needs no fenced lock */
        @Override
        protected MessageConsumptionMode inboxMessageConsumptionMode() {
            return MessageConsumptionMode.GlobalCompetingConsumers;
        }

        @Override
        protected int forwardPageSize() {
            return 50;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added added, OrderedMessage message) throws InterruptedException {
            entered.countDown();
            assertThat(release.await(30, TimeUnit.SECONDS)).as("handler released").isTrue();
            keys.put(added.amount(), message.getKey());
            handled.merge(added.amount(), 1, Integer::sum);
            CausationContext.current().ifPresent(cause -> causedBy.put(added.amount(), cause.toString()));
            metaData.put(added.amount(), message.getMetaData());
        }

        long undelivered() {
            return inbox().orElseThrow().getNumberOfUndeliveredMessages();
        }
    }

    private Inboxes inboxes() {
        return Inboxes.durableQueueBasedInboxes(durableQueues, mock(FencedLockManager.class));
    }

    /** Inboxes whose inbox notes the enqueue of a page holding amount {@link #X} */
    private Inboxes notingEnqueueOfX(AtomicBoolean enqueuedX) {
        var real = inboxes();
        return proxy(Inboxes.class, (proxy, method, args) -> {
            var result = invoke(method, real, args);
            if (!(result instanceof Inbox inbox)) {
                return result;
            }
            return proxy(Inbox.class, (inboxProxy, inboxMethod, inboxArgs) -> {
                var inboxResult = invoke(inboxMethod, inbox, inboxArgs);
                if ("addMessagesReceived".equals(inboxMethod.getName()) && inboxArgs[0] instanceof List<?> messages
                        && messages.stream().anyMatch(message -> message instanceof Message m && m.getPayload() instanceof Added added && added.amount() == X)) {
                    enqueuedX.set(true);
                }
                return inboxResult == inbox ? inboxProxy : inboxResult;
            });
        });
    }

    /**
     * Page transactions whose commit fails once, rolled back, for the first page that enqueued amount {@link #X}: the page
     * fails after its enqueue returned and is redelivered. Failing in the inbox call instead would also roll back an
     * enqueue made in a unit of work of its own
     */
    private PageTransactionSource failingOnceAfterEnqueueOfX(AtomicBoolean enqueuedX, AtomicBoolean failed) {
        var real = source(SourceKind.JDBI, Set.of());
        return () -> {
            var page = real.begin();
            return proxy(PageTransactionSource.OpenPage.class, (proxy, method, args) -> {
                if ("commit".equals(method.getName()) && enqueuedX.getAndSet(false) && failed.compareAndSet(false, true)) {
                    page.rollback();
                    throw new SQLException("fails once after the enqueue of " + X);
                }
                return invoke(method, page, args);
            });
        };
    }

    @Test
    void every_event_is_forwarded_exactly_once_when_a_page_fails_after_an_enqueue() throws Exception {
        exactlyOnceArm(Set.of());
    }

    @Test
    void must_fail_INBOX_FORWARD_OUTSIDE_PAGE_TRANSACTION() {
        assertThatThrownBy(() -> exactlyOnceArm(Set.of(ProcessorMutant.INBOX_FORWARD_OUTSIDE_PAGE_TRANSACTION))).isInstanceOf(AssertionError.class);
    }

    private void exactlyOnceArm(Set<ProcessorMutant> mutants) throws Exception {
        appendEvents(-1);
        var enqueuedX = new AtomicBoolean();
        var failed    = new AtomicBoolean();
        var processor = new Forwarding(List.of(ORDERS), notingEnqueueOfX(enqueuedX), failingOnceAfterEnqueueOfX(enqueuedX, failed), mutants);
        processor.start();
        try {
            var key = processor.projections().getFirst().key();
            awaitCaughtUp(key);
            awaitTrue("every event handled and the inbox drained", Duration.ofSeconds(30),
                      () -> processor.handled.size() == EVENTS && processor.undelivered() == 0);
            assertThat(failed).as("the page failed after an enqueue").isTrue();
            assertThat(processor.handled).allSatisfy((amount, times) -> assertThat(times).as("forwarded once: " + amount).isEqualTo(1));
            assertThat(parked(key)).isEmpty();
        } finally {
            processor.stop();
        }
    }

    @Test
    void forwards_handled_payloads_with_metadata_and_cause_and_follows_an_unregistered_type_across_a_restart() throws Exception {
        appendEvents(-1);
        appendOne(ORDERS, "o0", new Noted("no handler"));
        var processor = new Forwarding(List.of(ORDERS, INVOICES), inboxes(), Set.of());
        processor.start();
        try {
            assertThat(processor.isStarted()).isTrue();
            assertThat(processor.projections()).extracting(projection -> projection.key().aggregateType()).containsExactly(ORDERS, INVOICES);
            var key = processor.projections().getFirst().key();
            awaitTrue("caught up past the unhandled event", Duration.ofSeconds(20), () -> resumePoint(key) > EVENTS + 1);
            awaitTrue("every event handled", Duration.ofSeconds(20), () -> processor.handled.size() == EVENTS);
            assertThat(processor.undelivered()).as("the unhandled payload is not forwarded").isZero();
            assertThat(processor.metaData.get(1)).containsKey(EventLogInboxProcessor.EVENT_ID_METADATA_KEY);
            assertThat(processor.causedBy.get(1)).isEqualTo(processor.metaData.get(1).get(EventLogInboxProcessor.EVENT_ID_METADATA_KEY));

            processor.stop();
            assertThat(processor.isStarted()).isFalse();
            processor.start();
            appendOne(INVOICES, "i1", new Added("i1", 1000));
            awaitTrue("the restarted processor forwards the registered type's event", Duration.ofSeconds(20), () -> processor.handled.containsKey(1000));
            assertThat(processor.handled).allSatisfy((amount, times) -> assertThat(times).as("forwarded once: " + amount).isEqualTo(1));
        } finally {
            processor.stop();
        }
    }

    @Test
    void two_aggregate_types_sharing_an_id_are_both_handled_on_queues_unique_per_key_and_order() throws Exception {
        ShardOwnedSchema.recreate(pool);
        ShardOwnedSchema.registerQueue(pool, dk.trustworks.essentials.components.queue.shardowned.spi.QueueName.of("Inbox:forwarding"), 2);
        try (var messageQueues = new EventLogPartitionedViewProcessorIT.RegisteredMessageQueues(pool, "it-instance")) {
            var shardOwned = ShardOwnedDurableQueues.builder()
                                                    .setQueues(messageQueues)
                                                    .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                                    .setUnitOfWorkFactory(unitOfWorkFactory)
                                                    .setDataSource(pool)
                                                    .build();
            shardOwned.start();
            var processor = new Forwarding(List.of(ORDERS, INVOICES), Inboxes.durableQueueBasedInboxes(shardOwned, mock(FencedLockManager.class)), Set.of());
            processor.release = new CountDownLatch(1);
            try {
                processor.start();
                appendOne(ORDERS, "shared", new Added("shared", 1));
                assertThat(processor.entered.await(20, TimeUnit.SECONDS)).as("the order event is being handled, so still queued").isTrue();

                appendOne(INVOICES, "shared", new Added("shared", 2));
                var invoices = processor.projections().getLast().key();
                awaitTrue("the invoice event forwarded", Duration.ofSeconds(20), () -> resumePoint(invoices) > 1);
                processor.release.countDown();

                awaitTrue("both events at event order 0 handled", Duration.ofSeconds(10), () -> processor.handled.size() == 2 && processor.undelivered() == 0);
                assertThat(processor.handled).containsOnly(Map.entry(1, 1), Map.entry(2, 1));
                assertThat(processor.keys).as("the handlers see the plain aggregate id").containsOnly(Map.entry(1, "shared"), Map.entry(2, "shared"));
            } finally {
                processor.release.countDown();
                processor.stop();
                shardOwned.stop();
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
