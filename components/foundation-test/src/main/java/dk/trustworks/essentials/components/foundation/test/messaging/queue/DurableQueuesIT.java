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

package dk.trustworks.essentials.components.foundation.test.messaging.queue;

import dk.trustworks.essentials.components.foundation.json.JSONSerializer;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.*;
import dk.trustworks.essentials.components.foundation.test.messaging.queue.test_data.*;
import dk.trustworks.essentials.components.foundation.transaction.*;
import dk.trustworks.essentials.components.foundation.types.CorrelationId;
import dk.trustworks.essentials.shared.collections.Lists;
import dk.trustworks.essentials.shared.interceptor.*;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.Stream;
import org.slf4j.*;

import static dk.trustworks.essentials.shared.MessageFormatter.msg;
import static org.assertj.core.api.Assertions.assertThat;

public abstract class DurableQueuesIT<DURABLE_QUEUES extends DurableQueues, UOW extends UnitOfWork, UOW_FACTORY extends UnitOfWorkFactory<UOW>> {
    private static final Logger log = LoggerFactory.getLogger(DurableQueuesIT.class);

    protected UOW_FACTORY         unitOfWorkFactory;
    protected DURABLE_QUEUES      durableQueues;
    protected ProxyJSONSerializer jsonSerializerProxy;


    @BeforeEach
    void setup() {
        unitOfWorkFactory = createUnitOfWorkFactory();
        resetQueueStorage(unitOfWorkFactory);

        jsonSerializerProxy = new ProxyJSONSerializer(createJSONSerializer());

        durableQueues = createDurableQueues(unitOfWorkFactory, jsonSerializerProxy);
        durableQueues.start();
    }

    protected abstract JSONSerializer createJSONSerializer();

    @AfterEach
    void cleanup() {
        if (durableQueues != null) {
            durableQueues.stop();
        }
        releaseTestResources();
    }

    /**
     * Hook for subclasses to release per-test resources - typically a JDBC connection pool created in
     * {@code createUnitOfWorkFactory()}. Called after the queues have been stopped, so it is safe to close the
     * pool here.
     * <p>
     * Subclasses that create a pool per test method <b>must</b> override this: the Testcontainers database is
     * shared by every test in the class, so a pool left open per method eventually exhausts its max_connections.
     */
    protected void releaseTestResources() {
    }

    /**
     * Create the durable queues implementation
     * 
     * @param unitOfWorkFactory the unit of work factory
     * @param jsonSerializer the JSON serializer for message serialization
     * @return configured durable queues implementation
     */
    protected abstract DURABLE_QUEUES createDurableQueues(UOW_FACTORY unitOfWorkFactory, 
                                                         JSONSerializer jsonSerializer);

    protected abstract UOW_FACTORY createUnitOfWorkFactory();

    protected abstract void resetQueueStorage(UOW_FACTORY unitOfWorkFactory);

    protected <R> R withDurableQueue(Supplier<R> supplier) {
        return supplier.get();
    }

    protected void usingDurableQueue(Runnable action) {
        action.run();
    }

    /**
     * A message released because it never reached a handler (its consumer began stopping) is delivered again without
     * being charged a redelivery attempt, and keeps the error of any earlier, real attempt.
     */
    @Test
    void a_released_undelivered_message_is_redelivered_without_charging_a_redelivery_attempt() {
        // Given
        var queueName = QueueName.of("TestQueue");
        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234));
        var addedMessageId = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));
        assertThat(withDurableQueue(() -> durableQueues.getNextMessageReadyForDelivery(queueName))).isPresent();

        // When
        var released = withDurableQueue(() -> durableQueues.releaseUndeliveredMessage(addedMessageId, Duration.ZERO));

        // Then
        assertThat(released).isPresent();
        assertThat(released.get().isBeingDelivered()).isFalse();
        assertThat(released.get().getRedeliveryAttempts()).isEqualTo(0);
        assertThat(released.get().getLastDeliveryError()).isNull();
        // A message that is no longer being delivered is not released again
        assertThat(withDurableQueue(() -> durableQueues.releaseUndeliveredMessage(addedMessageId, Duration.ZERO))).isEmpty();

        // And it is redelivered, still uncharged
        var redelivered = withDurableQueue(() -> durableQueues.getNextMessageReadyForDelivery(queueName));
        assertThat(redelivered).isPresent();
        assertThat((CharSequence) redelivered.get().getId()).isEqualTo(addedMessageId);
        assertThat(redelivered.get().getRedeliveryAttempts()).isEqualTo(0);

        // When a real attempt fails, and the next delivery is released before reaching a handler
        usingDurableQueue(() -> durableQueues.retryMessage(addedMessageId, new RuntimeException("Handler failed"), Duration.ZERO));
        assertThat(withDurableQueue(() -> durableQueues.getNextMessageReadyForDelivery(queueName))).isPresent();
        released = withDurableQueue(() -> durableQueues.releaseUndeliveredMessage(addedMessageId, Duration.ZERO));

        // Then only the real attempt is counted, and its error is kept
        assertThat(released).isPresent();
        assertThat(released.get().getRedeliveryAttempts()).isEqualTo(1);
        assertThat(released.get().getLastDeliveryError()).contains("Handler failed");
        assertThat(withDurableQueue(() -> durableQueues.getNextMessageReadyForDelivery(queueName))).isPresent();
    }

    /**
     * Five messages, four of them queued as one batch: the batch shares one added timestamp, so only the id orders it.
     */
    @Test
    void paging_through_queued_and_dead_letter_messages_follows_the_requested_sort_order_and_returns_each_message_once() {
        // Given
        var queueName = QueueName.of("TestQueue");
        var ids       = new ArrayList<QueueEntryId>();
        ids.add(withDurableQueue(() -> durableQueues.queueMessage(queueName, Message.of(new OrderEvent.OrderAccepted(OrderId.random())))));
        awaitNextMillisecond();
        ids.addAll(withDurableQueue(() -> durableQueues.queueMessages(queueName,
                                                                      Stream.generate(() -> Message.of(new OrderEvent.OrderAccepted(OrderId.random())))
                                                                            .limit(4)
                                                                            .toList())));

        // Then
        var queued = inPagesOfTwo((start, size) -> durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, start, size));
        assertThat(queued).containsExactlyInAnyOrderElementsOf(ids);
        assertThat((CharSequence) queued.getFirst()).isEqualTo(ids.getFirst());
        assertThat(inPagesOfTwo((start, size) -> durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.DESC, start, size)))
                .isEqualTo(queued.reversed());

        // And when they are dead-lettered in another order
        ids.reversed().forEach(id -> usingDurableQueue(() -> durableQueues.markAsDeadLetterMessage(id)));

        // Then the dead letters are in the same order as the queued messages were
        assertThat(inPagesOfTwo((start, size) -> durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, start, size)))
                .isEqualTo(queued);
        assertThat(inPagesOfTwo((start, size) -> durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.DESC, start, size)))
                .isEqualTo(queued.reversed());
    }

    private static List<QueueEntryId> inPagesOfTwo(BiFunction<Long, Long, List<QueuedMessage>> readPage) {
        return Stream.of(0L, 2L, 4L)
                     .flatMap(startIndex -> readPage.apply(startIndex, 2L).stream())
                     .map(QueuedMessage::getId)
                     .toList();
    }

    /**
     * MongoDB stores the added timestamp in milliseconds, so messages queued in the same millisecond are ordered by their random id
     */
    private static void awaitNextMillisecond() {
        var now = System.currentTimeMillis();
        while (System.currentTimeMillis() == now) {
            Thread.onSpinWait();
        }
    }

    @Test
    void test_simple_enqueueing_and_afterwards_querying_queued_messages() {
        // Given
        var queueName = QueueName.of("TestQueue");

        // When
        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var idMsg1 = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        assertThat(durableQueues.getQueueNameFor(idMsg1)).isEqualTo(Optional.of(queueName));
        assertThat(durableQueues.getQueueNameFor(QueueEntryId.random())).isEmpty();
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));

        var message2 = Message.of(new OrderEvent.ProductAddedToOrder(OrderId.random(), ProductId.random(), 2),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));

        awaitNextMillisecond();
        var idMsg2 = withDurableQueue(() -> durableQueues.queueMessage(queueName, message2));

        var message3 = Message.of(new OrderEvent.OrderAccepted(OrderId.random()));
        awaitNextMillisecond();
        var idMsg3   = withDurableQueue(() -> durableQueues.queueMessage(queueName, message3));

        // Then
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(3);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(3);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);

        var queuedMessages = durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20);
        assertThat(queuedMessages).hasSize(3);

        assertThat(durableQueues.getQueuedMessage(idMsg1).get()).isEqualTo(queuedMessages.get(0));
        assertThat(queuedMessages.get(0).getMessage()).usingRecursiveComparison().isEqualTo(message1);
        assertThat((CharSequence) queuedMessages.get(0).getId()).isEqualTo(idMsg1);
        assertThat((CharSequence) queuedMessages.get(0).getQueueName()).isEqualTo(queueName);
        assertThat(queuedMessages.get(0).getAddedTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(0).getNextDeliveryTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(0).isDeadLetterMessage()).isFalse();
        assertThat(queuedMessages.get(0).getLastDeliveryError()).isEqualTo(null);
        assertThat(queuedMessages.get(0).getRedeliveryAttempts()).isEqualTo(0);
        assertThat(queuedMessages.get(0).getTotalDeliveryAttempts()).isEqualTo(0);

        assertThat(durableQueues.getQueuedMessage(idMsg2).get()).isEqualTo(queuedMessages.get(1));
        assertThat(queuedMessages.get(1).getMessage()).usingRecursiveComparison().isEqualTo(message2);
        assertThat((CharSequence) queuedMessages.get(1).getId()).isEqualTo(idMsg2);
        assertThat((CharSequence) queuedMessages.get(1).getQueueName()).isEqualTo(queueName);
        assertThat(queuedMessages.get(1).getAddedTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(1).getNextDeliveryTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(1).isDeadLetterMessage()).isFalse();
        assertThat(queuedMessages.get(1).getLastDeliveryError()).isEqualTo(null);
        assertThat(queuedMessages.get(1).getRedeliveryAttempts()).isEqualTo(0);
        assertThat(queuedMessages.get(1).getTotalDeliveryAttempts()).isEqualTo(0);

        assertThat(durableQueues.getQueuedMessage(idMsg3).get()).isEqualTo(queuedMessages.get(2));
        assertThat(queuedMessages.get(2).getMessage()).usingRecursiveComparison().isEqualTo(message3);
        assertThat((CharSequence) queuedMessages.get(2).getId()).isEqualTo(idMsg3);
        assertThat((CharSequence) queuedMessages.get(2).getQueueName()).isEqualTo(queueName);
        assertThat(queuedMessages.get(2).getAddedTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(2).getNextDeliveryTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(2).isDeadLetterMessage()).isFalse();
        assertThat(queuedMessages.get(2).getLastDeliveryError()).isEqualTo(null);
        assertThat(queuedMessages.get(2).getRedeliveryAttempts()).isEqualTo(0);
        assertThat(queuedMessages.get(2).getTotalDeliveryAttempts()).isEqualTo(0);

        // Then verify queryForMessagesSoonReadyForDelivery
        var nextMessages = durableQueues.queryForMessagesSoonReadyForDelivery(queueName,
                                                                              Instant.now().minusSeconds(2),
                                                                              10);
        assertThat(nextMessages).hasSize(3);
        assertThat((CharSequence) nextMessages.get(0).id).isEqualTo(queuedMessages.get(0).getId());
        assertThat(nextMessages.get(0).addedTimestamp).isEqualTo(queuedMessages.get(0).getAddedTimestamp().toInstant());
        assertThat(nextMessages.get(0).nextDeliveryTimestamp).isEqualTo(queuedMessages.get(0).getNextDeliveryTimestamp().toInstant());

        assertThat((CharSequence) nextMessages.get(1).id).isEqualTo(queuedMessages.get(1).getId());
        assertThat(nextMessages.get(1).addedTimestamp).isEqualTo(queuedMessages.get(1).getAddedTimestamp().toInstant());
        assertThat(nextMessages.get(1).nextDeliveryTimestamp).isEqualTo(queuedMessages.get(1).getNextDeliveryTimestamp().toInstant());

        assertThat((CharSequence) nextMessages.get(2).id).isEqualTo(queuedMessages.get(2).getId());
        assertThat(nextMessages.get(2).addedTimestamp).isEqualTo(queuedMessages.get(2).getAddedTimestamp().toInstant());
        assertThat(nextMessages.get(2).nextDeliveryTimestamp).isEqualTo(queuedMessages.get(2).getNextDeliveryTimestamp().toInstant());


        nextMessages = durableQueues.queryForMessagesSoonReadyForDelivery(queueName,
                                                                          Instant.now().minusSeconds(2),
                                                                          2);
        assertThat(nextMessages).hasSize(2);

        // And When
        var numberOfDeletedMessages = durableQueues.purgeQueue(queueName);

        // Then
        assertThat(numberOfDeletedMessages).isEqualTo(3);
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);
    }

    @Test
    void verify_queued_messages_are_dequeued_in_order() {
        // Given
        var queueName = QueueName.of("TestQueue");
        durableQueues.purgeQueue(queueName);

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var idMsg1 = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));

        var message2 = Message.of(new OrderEvent.ProductAddedToOrder(OrderId.random(), ProductId.random(), 2),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));

        var idMsg2 = withDurableQueue(() -> durableQueues.queueMessage(queueName, message2));

        var message3 = Message.of(new OrderEvent.OrderAccepted(OrderId.random()));
        var idMsg3   = withDurableQueue(() -> durableQueues.queueMessage(queueName, message3));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(3);
        assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(3);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler();

        // When
        var consumer = durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                                      .setQueueName(queueName)
                                                                      .setRedeliveryPolicy(
                                                                              RedeliveryPolicy.fixedBackoff()
                                                                                              .setRedeliveryDelay(Duration.ofMillis(200))
                                                                                              .setMaximumNumberOfRedeliveries(5)
                                                                                              .build())
                                                                      .setParallelConsumers(1)
                                                                      .setQueueMessageHandler(recordingQueueMessageHandler)
                                                                      .build());
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(3));
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));
        assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);

        var messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(message2);
        assertThat(messages.get(2)).usingRecursiveComparison().isEqualTo(message3);

        // Even when the Queue is empty DurableQueues still return queues that have an active consumer
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));
        consumer.cancel();
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of());
    }

    @Test
    void verify_a_message_queues_as_a_dead_letter_message_is_marked_as_such_and_will_not_be_delivered_to_the_consumer() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var idMsg1 = withDurableQueue(() -> durableQueues.queueMessageAsDeadLetterMessage(queueName, message1, new RuntimeException("On purpose")));
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));
        assertThat(durableQueues.getQueueNameFor(idMsg1)).isEqualTo(Optional.of(queueName));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(1);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(1);
        var deadLetterMessages = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20);
        assertThat(deadLetterMessages).hasSize(1);
        assertThat((CharSequence) deadLetterMessages.get(0).getId()).isEqualTo(idMsg1);

        // When
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler();
        var consumer                     = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5), 1, recordingQueueMessageHandler);

        // When
        Awaitility.await()
                  .during(Duration.ofMillis(1990))
                  .atMost(Duration.ofSeconds(60))
                  .until(() -> recordingQueueMessageHandler.messages.size() == 0);

        consumer.cancel();
        // Even when the consumer is stopped, DurableQueues will return our queuename as it has a deadletter message
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));
    }

    /**
     * Makes stopping a consumer interrupt its running handlers at once instead of first waiting
     * {@link DurableQueues#consumerStopTimeout()} for them to finish. A test whose handler only ends when interrupted
     * calls it, so it does not wait the timeout out. Override with the implementation's setter; by default it does nothing.
     */
    protected void interruptRunningHandlersAtOnceOnStop(DURABLE_QUEUES durableQueues) {
    }

    /**
     * Stopping a consumer interrupts the handler threads. A handler blocked in I/O then fails with an interrupt it did
     * not cause - a Kafka send throws {@code InterruptException} and re-sets the interrupt flag, which is what this
     * handler imitates. The redelivery policy allows no redeliveries, so classifying that failure would dead-letter
     * the message on its first attempt; the centralized fetcher used to do so on every policy. The message must
     * instead be handed back and reach the next consumer.
     */
    @Test
    void a_message_whose_handler_is_interrupted_by_the_consumer_stopping_is_redelivered_not_dead_lettered() {
        // Given
        var queueName = QueueName.of("TestQueue");
        var message   = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234));
        withDurableQueue(() -> durableQueues.queueMessage(queueName, message));

        // The handler below runs until it is interrupted: stop without the graceful wait, which would only delay the interrupt
        interruptRunningHandlersAtOnceOnStop(durableQueues);
        var handlerStarted  = new CountDownLatch(1);
        var handlerFinished = new CountDownLatch(1);
        var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 0), 1, queuedMessage -> {
            handlerStarted.countDown();
            try {
                Thread.sleep(Duration.ofSeconds(60));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while sending", e);
            } finally {
                handlerFinished.countDown();
            }
        });
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> handlerStarted.getCount() == 0);

        // When
        consumer.cancel();

        // Then
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> handlerFinished.getCount() == 0);
        Awaitility.await()
                  .during(Duration.ofMillis(500))
                  .atMost(Duration.ofSeconds(10))
                  .until(() -> durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName) == 0);

        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler();
        var nextConsumer                 = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 0), 1, recordingQueueMessageHandler);
        Awaitility.await()
                  .atMost(Duration.ofSeconds(30))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(1));
        assertThat(recordingQueueMessageHandler.messages.peek()).usingRecursiveComparison().isEqualTo(message);
        assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
        nextConsumer.cancel();
    }

    @Test
    void verify_a_that_as_long_as_an_ordered_message_with_same_key_and_a_lower_key_order_exists_as_a_dead_letter_message_then_no_further_messages_with_the_same_key_will_be_delivered() {
        // Given
        var queueName = QueueName.of("TestQueue");


        var key1         = "Key1";
        var key1Messages = List.of("Key1Msg1", "Key1Msg2", "Key1Msg3", "Key1Msg4", "Key1Msg5");
        var key2         = "Key2";
        var key2Messages = List.of("Key2Msg1", "Key2Msg2", "Key2Msg3", "Key2Msg4", "Key2Msg5");


        usingDurableQueue(() -> {
            // Queue all key1 messages, but queue Key1Msg3 as a DeadLetterMessage
            Lists.toIndexedStream(key1Messages).forEach(indexedMessage -> {
                if (indexedMessage._2.equals("Key1Msg3")) {
                    durableQueues.queueMessageAsDeadLetterMessage(queueName,
                                                                  OrderedMessage.of(indexedMessage._2,
                                                                                    key1,
                                                                                    indexedMessage._1),
                                                                  new RuntimeException("On purpose"));
                } else {
                    durableQueues.queueMessage(queueName,
                                               OrderedMessage.of(indexedMessage._2,
                                                                 key1,
                                                                 indexedMessage._1),
                                               Duration.ofMillis(100));
                }
            });
            // Queue all key2 messages
            Lists.toIndexedStream(key2Messages).forEach(indexedMessage -> {
                durableQueues.queueMessage(queueName,
                                           OrderedMessage.of(indexedMessage._2,
                                                             key2,
                                                             indexedMessage._1),
                                           Duration.ofMillis(100));
            });
        });

        var expectedQueueMessageCount = key1Messages.size() + key2Messages.size() - 1; // -1 because Key1Msg3 is queued as a DeadLetterMessage
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(expectedQueueMessageCount);
        var deadLetterMessages = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20);
        assertThat(deadLetterMessages).hasSize(1);
        assertThat(deadLetterMessages.get(0).getPayload()).isEqualTo(key1Messages.get(2));
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(expectedQueueMessageCount);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(1);
        var key1Msg3EntryId = deadLetterMessages.get(0).getId();

        // When
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler();
        var consumer                     = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 1), 2, recordingQueueMessageHandler);

        // Then all key2 messages are delivered, but only messages with key_order < Key1Msg3 are delivered for key1
        Awaitility.waitAtMost(Duration.ofSeconds(60))
                  .untilAsserted(() -> {
                      assertThat(recordingQueueMessageHandler.messages).hasSize(key2Messages.size() + 2); // + 2 for Key1Msg1 and Key1Msg2
                  });

        assertThat(recordingQueueMessageHandler.messages.stream().map(o -> (String) o.getPayload()))
                .containsOnly("Key1Msg1", "Key1Msg2", "Key2Msg1", "Key2Msg2", "Key2Msg3", "Key2Msg4", "Key2Msg5");
        recordingQueueMessageHandler.messages.clear();

        // And When Resurrecting key1Msg3
        usingDurableQueue(() -> durableQueues.resurrectDeadLetterMessage(key1Msg3EntryId, Duration.ofMillis(10)));

        // Then the remaining key1 messages are delivered
        Awaitility.waitAtMost(Duration.ofSeconds(60))
                  .untilAsserted(() -> {
                      // Some DurableQueues implementations may choose to mark messages as dead letter messages in case a message with the same key and a lower order is already marked as a dead letter message
                      // So in this case let's resurrect these messages
                      var newDeadLetterMessages = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20);
                      if (!newDeadLetterMessages.isEmpty()) {
                          newDeadLetterMessages.forEach(queuedMessage -> {
                              log.info("Resurrected new DeadLetterMessage: {}", queuedMessage);
                              usingDurableQueue(() -> durableQueues.resurrectDeadLetterMessage(queuedMessage.getId(), Duration.ofMillis(10)));
                          });
                      }
                      assertThat(recordingQueueMessageHandler.messages).hasSize(3); // 3 for "Key1Msg3", "Key1Msg4", "Key1Msg5"
                  });

        assertThat(recordingQueueMessageHandler.messages.stream().map(o -> (String) o.getPayload()))
                .containsOnly("Key1Msg3", "Key1Msg4", "Key1Msg5");

        consumer.cancel();
    }

    @Test
    void verify_hasOrderedMessageQueuedForKey() {
        // Given
        var queueName = QueueName.of("TestQueue");
        durableQueues.purgeQueue(queueName);
        var otherQueueName = QueueName.of("OtherQueueName");
        durableQueues.purgeQueue(otherQueueName);

        var key1 = "Key1";
        var key2 = "Key2";
        var nonExistentKey = "NonExistentKey";

        // When no messages are queued
        // Then
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();

        // When queuing an ordered message with key1
        usingDurableQueue(() -> {
            durableQueues.queueMessage(queueName, OrderedMessage.of("Message1", key1, 0));
        });

        // Then
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isTrue();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();

        // When queuing an ordered message with key2
        usingDurableQueue(() -> {
            durableQueues.queueMessage(queueName, OrderedMessage.of("Message2", key2, 0));
        });

        // Then
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isTrue();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isTrue();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.getKeysWithOrderedMessagesQueued(queueName, List.of(key1, nonExistentKey, key2))).containsExactlyInAnyOrder(key1, key2);
        assertThat(durableQueues.getKeysWithOrderedMessagesQueued(otherQueueName, List.of(key1, key2))).isEmpty();
        assertThat(durableQueues.getKeysWithOrderedMessagesQueued(queueName, List.of())).isEmpty();

        // When acknowledging all messages
        var queuedMessages = durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 10);
        usingDurableQueue(() -> {
            queuedMessages.forEach(message -> durableQueues.acknowledgeMessageAsHandled(message.getId()));
        });


        // Then
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();

        // When queuing a dead letter message with key1
        usingDurableQueue(() -> {
            durableQueues.queueMessageAsDeadLetterMessage(queueName, 
                                                         OrderedMessage.of("DeadLetterMessage", key1, 1),
                                                         new RuntimeException("On purpose"));
        });

        // Then - should still return true for key1 since the method ignores the dead letter flag
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isTrue();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();

        // When deleting all dead-letter messages
        var deadLetterMessages = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 10);
        usingDurableQueue(() -> {
            deadLetterMessages.forEach(message -> durableQueues.deleteMessage(message.getId()));
        });
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key1)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, key2)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(queueName, nonExistentKey)).isFalse();
        assertThat(durableQueues.hasOrderedMessageQueuedForKey(otherQueueName, nonExistentKey)).isFalse();
    }

    @Test
    void verify_failed_messages_are_redelivered() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 12345),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        usingDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);

        AtomicInteger deliveryCountForMessage1 = new AtomicInteger();
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler(msg -> {
            var count = deliveryCountForMessage1.incrementAndGet();
            if (count <= 3) {
                throw new RuntimeException("Thrown on purpose. Delivery count: " + deliveryCountForMessage1);
            }
        });

        // When
        var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5), 1, recordingQueueMessageHandler);

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(4)); // 3 redeliveries and 1 final delivery
        var messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(2)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(3)).usingRecursiveComparison().isEqualTo(message1);

        consumer.cancel();
    }

    @Test
    void verify_a_message_that_failed_too_many_times_is_marked_as_dead_letter_message_AND_the_message_can_be_resurrected() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 123456),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var message1Id = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);
        AtomicInteger deliveryCountForMessage1 = new AtomicInteger();
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler(msg -> {
            var count = deliveryCountForMessage1.incrementAndGet();
            if (count <= 6) { // 1 initial delivery and 5 redeliveries - after that the message will be marked as a dead letter message. On resurrection that message will be delivered without error
                throw new RuntimeException("Thrown on purpose. Delivery count: " + deliveryCountForMessage1);
            }
        });

        // When
        var consumer = durableQueues.consumeFromQueue(queueName,
                                                      RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5), 1, recordingQueueMessageHandler
                                                     );

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(6)); // 6 in total (1 initial delivery and 5 redeliveries)
        var messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(2)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(3)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(4)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(5)).usingRecursiveComparison().isEqualTo(message1);

        // The handler records the message before it throws, so the 6th delivery is seen before its failure is marked as a dead letter
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> assertThat(withDurableQueue(() -> durableQueues.getDeadLetterMessage(message1Id))).isPresent());
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0); // Dead letter messages is not counted
        var deadLetterMessage = withDurableQueue(() -> durableQueues.getDeadLetterMessage(message1Id));
        assertThat(deadLetterMessage).isPresent();
        assertThat(deadLetterMessage.get().getMessage()).usingRecursiveComparison().isEqualTo(message1);
        assertThat(deadLetterMessage.get().getTotalDeliveryAttempts()).isEqualTo(6); // 1 initial delivery and 5 redeliveries
        assertThat(deadLetterMessage.get().getRedeliveryAttempts()).isEqualTo(5);
        var firstDeadLetterMessage = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20).get(0);
        assertThat(deadLetterMessage.get()).usingRecursiveComparison().isEqualTo(firstDeadLetterMessage);

        // And When
        var wasResurrectedResult = withDurableQueue(() -> durableQueues.resurrectDeadLetterMessage(message1Id, Duration.ofMillis(1000)));
        assertThat(wasResurrectedResult).isPresent();

        // Then
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> {
                      assertThat(recordingQueueMessageHandler.messages).hasSize(7); // 7 in total (1 initial delivery and 5 redeliveries and 1 final delivery for the resurrected message)
                  });
        messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(6)).usingRecursiveComparison().isEqualTo(message1);

        Awaitility.waitAtMost(Duration.ofMillis(500))
                  .untilAsserted(() -> assertThat(durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20)).isEmpty());
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20)).isEmpty();

        consumer.cancel();
    }

    @Test
    void test_two_stage_redelivery_where_a_message_about_to_be_marked_as_a_deadletter_message_is_queued_with_a_redelivery_delay() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 123456),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var message1Id = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(1);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);

        AtomicInteger deliveryCountForMessage1 = new AtomicInteger();
        var           totalExpectedDeliveries  = 1 + 5 + 3;
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler(msg -> {
            var count = deliveryCountForMessage1.incrementAndGet();
            if (count <= totalExpectedDeliveries) { // 1 initial delivery and 5 redeliveries - after that the message will be marked as a dead letter message.
                // After that we will queue the message from an interceptor with a delay and run with 2 additional retries (so 3 additional deliveries)
                throw new RuntimeException("Thrown on purpose. Delivery count: " + deliveryCountForMessage1);
            }
        });

        // Add interceptor
        durableQueues.addInterceptor(new DurableQueuesInterceptor() {
            private DurableQueues durableQueues;

            @Override
            public void setDurableQueues(DurableQueues durableQueues) {
                this.durableQueues = durableQueues;
            }

            @Override
            public Optional<QueuedMessage> intercept(MarkAsDeadLetterMessage operation, InterceptorChain<MarkAsDeadLetterMessage, Optional<QueuedMessage>, DurableQueuesInterceptor> interceptorChain) {
                var queuedMessage = durableQueues.getQueuedMessage(operation.queueEntryId).get();
                log.info("MarkAsDeadLetterMessage: {}", queuedMessage);
                if (queuedMessage.getTotalDeliveryAttempts() < totalExpectedDeliveries + 1) {
                    log.info("---------------> Overriding decision to mark as dead letter message for message {}. Total delivery attempts is {}", operation.queueEntryId, queuedMessage.getTotalDeliveryAttempts());
                    // Complete marking as dead letter message
                    if (interceptorChain.proceed().isEmpty()) {
                        throw new RuntimeException(msg("Failed to mark message '{}' as Dead Letter Message", operation.queueEntryId));
                    }
                    // Resurrect the message with delay again
                    return durableQueues.resurrectDeadLetterMessage(queuedMessage.getId(),
                                                                    Duration.ofSeconds(1));
                } else {
                    // Continue and Mark as Dead Letter Message
                    log.info("---------------> Gave up on Redelivery");
                    return interceptorChain.proceed();
                }
            }
        });

        // When
        var consumer = durableQueues.consumeFromQueue(queueName,
                                                      RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5), 1, recordingQueueMessageHandler
                                                     );

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(20))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(totalExpectedDeliveries + 1)); // 10 in total (1 initial delivery and 5 redeliveries + 1 resurrection delivery and 2 additional redelivieries + final delivery)
        var messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(2)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(3)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(4)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(5)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(6)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(7)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(8)).usingRecursiveComparison().isEqualTo(message1);
        assertThat(messages.get(9)).usingRecursiveComparison().isEqualTo(message1);

        // The handler records the message before it returns, so the final delivery is seen before it is acknowledged
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0)); // Message was delivered
        var deadLetterMessage = withDurableQueue(() -> durableQueues.getDeadLetterMessage(message1Id));
        assertThat(deadLetterMessage).isEmpty();
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);


        consumer.cancel();
    }

    @Test
    void verify_a_message_can_manually_be_marked_as_dead_letter_message_AND_the_message_can_afterwards_be_resurrected() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 123456),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var message1Id = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);
        var hasMessageBeenMarkedAsDeadLetterMessage = new AtomicBoolean();
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler(msg -> {
            if (!hasMessageBeenMarkedAsDeadLetterMessage.get()) {
                hasMessageBeenMarkedAsDeadLetterMessage.set(true);
                durableQueues.markAsDeadLetterMessage(message1Id);
            }
        });

        // When
        var consumer = durableQueues.consumeFromQueue(queueName,
                                                      RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5), 1, recordingQueueMessageHandler
                                                     );

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> assertThat(recordingQueueMessageHandler.messages).hasSize(1)); // 1 delivery where the message was marked as a dead-letter-message
        var messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(0)).usingRecursiveComparison().isEqualTo(message1);

        Awaitility.waitAtMost(Duration.ofSeconds(4))
                .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));  // Dead letter messages is not counted

        var deadLetterMessage = withDurableQueue(() -> durableQueues.getDeadLetterMessage(message1Id));
        assertThat(deadLetterMessage).isPresent();
        assertThat(deadLetterMessage.get().getMessage()).usingRecursiveComparison().isEqualTo(message1);
        assertThat(deadLetterMessage.get().getTotalDeliveryAttempts()).isEqualTo(1); // 1 initial delivery
        assertThat(deadLetterMessage.get().getRedeliveryAttempts()).isEqualTo(0);
        assertThat(deadLetterMessage.get().getLastDeliveryError()).isNull();
        var firstDeadLetterMessage = durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20).get(0);
        assertThat(deadLetterMessage.get()).usingRecursiveComparison().isEqualTo(firstDeadLetterMessage);

        // And When
        var wasResurrectedResult = withDurableQueue(() -> durableQueues.resurrectDeadLetterMessage(message1Id, Duration.ofMillis(1000)));
        assertThat(wasResurrectedResult).isPresent();

        // Then
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);
        Awaitility.waitAtMost(Duration.ofSeconds(4))
                  .untilAsserted(() -> {
                      assertThat(recordingQueueMessageHandler.messages).hasSize(2); // 1 initial delivery and 1 redelivery for the resurrected message
                  });
        messages = new ArrayList<>(recordingQueueMessageHandler.messages);
        assertThat(messages.get(1)).usingRecursiveComparison().isEqualTo(message1);

        Awaitility.waitAtMost(Duration.ofMillis(500))
                  .untilAsserted(() -> assertThat(durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20)).isEmpty());
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getDeadLetterMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20)).isEmpty();

        consumer.cancel();
    }

    @Test
    void test_messagehandler_with_call_to_markForRedeliveryIn() {
        // Given
        var queueName = QueueName.of("TestQueue");

        // When
        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var idMsg1 = withDurableQueue(() -> durableQueues.queueMessage(queueName, message1));

        var queuedMessages = durableQueues.getQueuedMessages(queueName, DurableQueues.QueueingSortOrder.ASC, 0, 20);
        assertThat(queuedMessages).hasSize(1);

        assertThat(durableQueues.getQueuedMessage(idMsg1).get()).isEqualTo(queuedMessages.get(0));
        assertThat(queuedMessages.get(0).getMessage()).usingRecursiveComparison().isEqualTo(message1);
        assertThat((CharSequence) queuedMessages.get(0).getId()).isEqualTo(idMsg1);
        assertThat((CharSequence) queuedMessages.get(0).getQueueName()).isEqualTo(queueName);
        assertThat(queuedMessages.get(0).getAddedTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(0).getNextDeliveryTimestamp()).isBefore(OffsetDateTime.now(Clock.systemUTC()));
        assertThat(queuedMessages.get(0).isDeadLetterMessage()).isFalse();
        assertThat(queuedMessages.get(0).getLastDeliveryError()).isEqualTo(null);
        assertThat(queuedMessages.get(0).getRedeliveryAttempts()).isEqualTo(0);
        assertThat(queuedMessages.get(0).getTotalDeliveryAttempts()).isEqualTo(0);

        var msgHandler = new QueuedMessageHandler() {
            List<QueuedMessage> messages = new CopyOnWriteArrayList<>();

            @Override
            public void handle(QueuedMessage message) {
                messages.add(message);
                if (message.getTotalDeliveryAttempts() < 3) {
                    message.markForRedeliveryIn(Duration.ofMillis(150));
                }
            }
        };

        // When
        durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                       .setQueueName(queueName)
                                                       .setRedeliveryPolicy(
                                                               RedeliveryPolicy.fixedBackoff()
                                                                               .setRedeliveryDelay(Duration.ofMillis(200))
                                                                               .setMaximumNumberOfRedeliveries(5)
                                                                               .build())
                                                       .setParallelConsumers(1)
                                                       .setQueueMessageHandler(msgHandler)
                                                       .build());
        assertThat(durableQueues.getQueueNames()).isEqualTo(Set.of(queueName));

        // Then
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> assertThat(msgHandler.messages).hasSize(3));
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));
        assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedMessages()).isEqualTo(0);
        assertThat(durableQueues.getQueuedMessageCountsFor(queueName).numberOfQueuedDeadLetterMessages()).isEqualTo(0);


        assertThat(msgHandler.messages.get(0).getLastDeliveryError()).isNull();
        assertThat(msgHandler.messages.get(0).isManuallyMarkedForRedelivery()).isTrue();
        assertThat(msgHandler.messages.get(1).isManuallyMarkedForRedelivery()).isTrue();
        assertThat(msgHandler.messages.get(1).getLastDeliveryError()).isEqualTo(RetryMessage.MANUALLY_REQUESTED_REDELIVERY);
        assertThat(msgHandler.messages.get(2).getLastDeliveryError()).isEqualTo(RetryMessage.MANUALLY_REQUESTED_REDELIVERY);
        assertThat(msgHandler.messages.get(2).isManuallyMarkedForRedelivery()).isFalse();
    }

    @Test
    void verify_json_deserialization_problem_causes_message_to_be_marked_as_dead_letter_message() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 123456),
                                 MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                    "trace_id", UUID.randomUUID().toString()));

        // Configure the proxy to corrupt the JSON during OrderEvent.OrderAdded deserialization to trigger a DurableQueueDeserializationException
        jsonSerializerProxy.enableJSONCorruptionDuringDeserialization(OrderEvent.OrderAdded.class);

        // When
        var messageId = withDurableQueue(() -> durableQueues.queueMessage(queueName, message));

        // The message is queued but should fail during deserialization
        var recordingQueueMessageHandler = new RecordingQueuedMessageHandler();
        var consumer = durableQueues.consumeFromQueue(queueName,
                                                      RedeliveryPolicy.fixedBackoff(Duration.ofMillis(200), 5),
                                                      1,
                                                      recordingQueueMessageHandler);

        // Then
        // Since deserialization fails immediately, the message should be marked as a dead letter
        // without being processed by the handler
        Awaitility.waitAtMost(Duration.ofSeconds(2))
                  .untilAsserted(() -> {
                      // The handler should not receive any messages since deserialization fails
                      assertThat(recordingQueueMessageHandler.messages).isEmpty();

                      // The message should be marked as a dead letter message
                      var deadLetterMessage = withDurableQueue(() -> durableQueues.getDeadLetterMessage(messageId));
                      assertThat(deadLetterMessage).isPresent();

                      // Check that it has the original message information
                      assertThat(deadLetterMessage.get().getMessage().getMetaData())
                              .usingRecursiveComparison()
                              .isEqualTo(message.getMetaData());

                      // Verify the error description references JSON deserialization
                      assertThat(deadLetterMessage.get().getLastDeliveryError())
                              .contains("DurableQueueDeserializationException");
                  });

        consumer.cancel();
    }

    @Test
    void verify_deserialization_failure_in_one_queue_does_not_block_other_queues() {
        // Given: Two queues - QueueA with a poison message, QueueB with a valid message
        var queueA = QueueName.of("QueueA");
        var queueB = QueueName.of("QueueB");

        durableQueues.purgeQueue(queueA);
        durableQueues.purgeQueue(queueB);

        // Queue a valid message to QueueB FIRST (before enabling corruption)
        var validMessage = Message.of(new OrderEvent.OrderAccepted(OrderId.random()));
        var validMsgId = withDurableQueue(() -> durableQueues.queueMessage(queueB, validMessage));

        // Queue a message to QueueA that will fail deserialization PERSISTENTLY
        // This simulates a permanently missing class (e.g., class was renamed/removed)
        var poisonMessage = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 12345));
        jsonSerializerProxy.enableJSONCorruptionDuringDeserialization(OrderEvent.OrderAdded.class, true);
        var poisonMsgId = withDurableQueue(() -> durableQueues.queueMessage(queueA, poisonMessage));

        try {
            // When: Start consumers for both queues
            var queueAHandler = new RecordingQueuedMessageHandler();
            var queueBHandler = new RecordingQueuedMessageHandler();

            var consumerA = durableQueues.consumeFromQueue(queueA,
                                                            RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3),
                                                            1, queueAHandler);
            var consumerB = durableQueues.consumeFromQueue(queueB,
                                                            RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3),
                                                            1, queueBHandler);

            // Then: QueueB should receive its message even though QueueA's message failed
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> {
                          // QueueB's valid message should be processed
                          assertThat(queueBHandler.messages).hasSize(1);
                          assertThat(queueBHandler.messages.peek().getPayload()).isInstanceOf(OrderEvent.OrderAccepted.class);

                          // QueueA's poison message should be marked as dead letter
                          // We can't use getDeadLetterMessage() because it would try to deserialize the payload again
                          // Instead, verify via queue counts
                          assertThat(durableQueues.getTotalMessagesQueuedFor(queueA)).isEqualTo(0);
                          assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueA)).isEqualTo(1);
                      });

            // QueueA handler should not have received any messages
            assertThat(queueAHandler.messages).isEmpty();

            consumerA.cancel();
            consumerB.cancel();
        } finally {
            // Always disable corruption to avoid affecting other tests
            jsonSerializerProxy.disableJSONCorruptionDuringDeserialization();
        }
    }


    // ------------------------------------------------------------------------------------------------------------
    // Interceptor operation replacement: an interceptor changes the input via the operation's setter and proceeds;
    // whatever it leaves on the operation is what the default behaviour (and the handler) acts on
    // ------------------------------------------------------------------------------------------------------------

    @Test
    void a_HandleQueuedMessage_interceptor_that_replaces_the_message_hands_the_replacement_to_the_handler() {
        // Given
        var queueName        = QueueName.of("TestQueue");
        var originalPayload  = new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234);
        var replacedPayload  = new OrderEvent.OrderAccepted(OrderId.random());
        var replacingInterceptor = new OuterPayloadReplacingInterceptor(payload -> replacedPayload);
        durableQueues.addInterceptor(replacingInterceptor);
        try {
            usingDurableQueue(() -> durableQueues.queueMessage(queueName, Message.of(originalPayload)));
            var handler = new RecordingQueuedMessageHandler();

            // When
            var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1), 1, handler);

            // Then
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(handler.messages).hasSize(1));
            assertThat(handler.messages.peek().getPayload()).isEqualTo(replacedPayload);
            assertThat(replacingInterceptor.payloadsSeen).containsExactly(originalPayload);
            // The queue entry the consumer selected is the one acknowledged
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));
            assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
            consumer.cancel();
        } finally {
            durableQueues.removeInterceptor(replacingInterceptor);
        }
    }

    @Test
    void two_ordered_HandleQueuedMessage_interceptors_that_replace_the_message_run_outer_first_and_the_handler_gets_the_inner_replacement() {
        // Given
        var queueName       = QueueName.of("TestQueue");
        var originalPayload = new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234);
        var outerPayload    = new OrderEvent.OrderAccepted(OrderId.random());
        var innerPayload    = new OrderEvent.ProductRemovedFromOrder(OrderId.random(), ProductId.random());
        var outer           = new OuterPayloadReplacingInterceptor(payload -> outerPayload);
        var inner           = new InnerPayloadReplacingInterceptor(payload -> innerPayload);
        // Added inner first, so the order comes from @InterceptorOrder and not from the order of registration
        durableQueues.addInterceptor(inner);
        durableQueues.addInterceptor(outer);
        try {
            usingDurableQueue(() -> durableQueues.queueMessage(queueName, Message.of(originalPayload)));
            var handler = new RecordingQueuedMessageHandler();

            // When
            var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1), 1, handler);

            // Then
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(handler.messages).hasSize(1));
            assertThat(outer.payloadsSeen).containsExactly(originalPayload);
            assertThat(inner.payloadsSeen).containsExactly(outerPayload);
            assertThat(handler.messages.peek().getPayload()).isEqualTo(innerPayload);
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));
            consumer.cancel();
        } finally {
            durableQueues.removeInterceptor(outer);
            durableQueues.removeInterceptor(inner);
        }
    }

    @Test
    void acknowledgedWithHandler_set_by_an_inner_interceptor_survives_an_outer_interceptor_replacing_the_message() {
        // Given
        var queueName              = QueueName.of("TestQueue");
        var inHandleChain          = new AtomicBoolean();
        var acksOutsideHandleChain = new AtomicInteger();
        var acksInsideHandleChain  = new AtomicInteger();
        var outer                  = new OuterHandleChainTrackingInterceptor(inHandleChain, new OrderEvent.OrderAccepted(OrderId.random()));
        var inner                  = new InnerAcknowledgingInterceptor(() -> durableQueues);
        DurableQueuesInterceptor ackCounter = new TestDurableQueuesInterceptor() {
            @Override
            public boolean intercept(AcknowledgeMessageAsHandled operation, InterceptorChain<AcknowledgeMessageAsHandled, Boolean, DurableQueuesInterceptor> interceptorChain) {
                if (inHandleChain.get()) {
                    acksInsideHandleChain.incrementAndGet();
                } else {
                    acksOutsideHandleChain.incrementAndGet();
                }
                return interceptorChain.proceed();
            }
        };
        durableQueues.addInterceptor(outer);
        durableQueues.addInterceptor(inner);
        durableQueues.addInterceptor(ackCounter);
        try {
            usingDurableQueue(() -> durableQueues.queueMessage(queueName, Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234))));
            var handler = new RecordingQueuedMessageHandler();

            // When
            var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1), 1, handler);

            // Then
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0));
            assertThat(handler.messages).hasSize(1);
            // The acknowledge can become visible (MongoDB deletes outside any transaction) before the consumer
            // thread records its result, so wait for the interceptor to record it instead of reading it at once
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(inner.acknowledgeResults).isNotEmpty());
            assertThat(inner.acknowledgeResults).containsExactly(true);
            // Exactly once: an interceptor that acknowledges in the handler's transaction (PostgreSQL's
            // SingleOperationTransactionDurableQueuesInterceptor) must not acknowledge again on top of the inner one
            assertThat(acksInsideHandleChain.get()).isEqualTo(1);
            // The consumer saw the flag on the operation and did not acknowledge the message a second time
            Awaitility.await()
                      .during(Duration.ofMillis(500))
                      .atMost(Duration.ofSeconds(2))
                      .until(() -> acksOutsideHandleChain.get() == 0);
            assertThat(durableQueues.getTotalDeadLetterMessagesQueuedFor(queueName)).isEqualTo(0);
            consumer.cancel();
        } finally {
            durableQueues.removeInterceptor(outer);
            durableQueues.removeInterceptor(inner);
            durableQueues.removeInterceptor(ackCounter);
        }
    }

    @Test
    void a_QueueMessage_interceptor_that_replaces_the_message_queues_the_replacement() {
        // Given
        var queueName       = QueueName.of("TestQueue");
        var replacedPayload = new OrderEvent.OrderAccepted(OrderId.random());
        DurableQueuesInterceptor replacingInterceptor = new TestDurableQueuesInterceptor() {
            @Override
            public QueueEntryId intercept(QueueMessage operation, InterceptorChain<QueueMessage, QueueEntryId, DurableQueuesInterceptor> interceptorChain) {
                operation.setMessage(operation.getMessage().withPayload(replacedPayload));
                return interceptorChain.proceed();
            }
        };
        durableQueues.addInterceptor(replacingInterceptor);
        try {
            // When
            var id = withDurableQueue(() -> durableQueues.queueMessage(queueName,
                                                                       Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                                                                  MessageMetaData.of("trace_id", "trace-1"))));

            // Then
            var queued = durableQueues.getQueuedMessage(id);
            assertThat(queued).isPresent();
            assertThat(queued.get().getPayload()).isEqualTo(replacedPayload);
            assertThat(queued.get().getMetaData().get("trace_id")).isEqualTo("trace-1");

            var handler  = new RecordingQueuedMessageHandler();
            var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1), 1, handler);
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(handler.messages).hasSize(1));
            assertThat(handler.messages.peek().getPayload()).isEqualTo(replacedPayload);
            consumer.cancel();
        } finally {
            durableQueues.removeInterceptor(replacingInterceptor);
        }
    }

    @Test
    void a_QueueMessages_interceptor_that_replaces_the_messages_queues_the_replacements() {
        // Given
        var queueName = QueueName.of("TestQueue");
        var orderId1  = OrderId.random();
        var orderId2  = OrderId.random();
        DurableQueuesInterceptor replacingInterceptor = new TestDurableQueuesInterceptor() {
            @Override
            public List<QueueEntryId> intercept(QueueMessages operation, InterceptorChain<QueueMessages, List<QueueEntryId>, DurableQueuesInterceptor> interceptorChain) {
                operation.setMessages(operation.getMessages()
                                               .stream()
                                               .<Message>map(message -> message.withPayload(new OrderEvent.OrderAccepted(((OrderEvent) message.getPayload()).orderId)))
                                               .toList());
                return interceptorChain.proceed();
            }
        };
        durableQueues.addInterceptor(replacingInterceptor);
        try {
            // When
            var ids = withDurableQueue(() -> durableQueues.queueMessages(queueName,
                                                                         List.of(Message.of(new OrderEvent.OrderAdded(orderId1, CustomerId.random(), 1)),
                                                                                 Message.of(new OrderEvent.OrderAdded(orderId2, CustomerId.random(), 2)))));

            // Then
            assertThat(ids).hasSize(2);
            assertThat(durableQueues.getQueuedMessage(ids.get(0)).get().getPayload()).isEqualTo(new OrderEvent.OrderAccepted(orderId1));
            assertThat(durableQueues.getQueuedMessage(ids.get(1)).get().getPayload()).isEqualTo(new OrderEvent.OrderAccepted(orderId2));

            var handler  = new RecordingQueuedMessageHandler();
            var consumer = durableQueues.consumeFromQueue(queueName, RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 1), 1, handler);
            Awaitility.waitAtMost(Duration.ofSeconds(5))
                      .untilAsserted(() -> assertThat(handler.messages).hasSize(2));
            assertThat(handler.messages.stream().map(Message::getPayload).toList())
                    .containsExactlyInAnyOrder(new OrderEvent.OrderAccepted(orderId1), new OrderEvent.OrderAccepted(orderId2));
            consumer.cancel();
        } finally {
            durableQueues.removeInterceptor(replacingInterceptor);
        }
    }

    /**
     * A {@link DurableQueuesInterceptor} for the tests, which needs no access to the {@link DurableQueues} it is added to
     */
    protected abstract static class TestDurableQueuesInterceptor implements DurableQueuesInterceptor {
        @Override
        public void setDurableQueues(DurableQueues durableQueues) {
        }
    }

    /**
     * Replaces the payload of the message being handled - via {@link QueuedMessage#withMessage(Message)}, so the queue
     * entry keeps its id - and records the payload it saw. Subclasses carry the {@link InterceptorOrder}, which an
     * anonymous class cannot.
     */
    protected abstract static class PayloadReplacingInterceptor extends TestDurableQueuesInterceptor {
        private final Function<Object, Object> replacement;
        final         List<Object>             payloadsSeen = new CopyOnWriteArrayList<>();

        protected PayloadReplacingInterceptor(Function<Object, Object> replacement) {
            this.replacement = replacement;
        }

        @Override
        public Void intercept(HandleQueuedMessage operation, InterceptorChain<HandleQueuedMessage, Void, DurableQueuesInterceptor> interceptorChain) {
            var message = operation.getMessage();
            payloadsSeen.add(message.getPayload());
            operation.setMessage(message.withMessage(message.getMessage().withPayload(replacement.apply(message.getPayload()))));
            return interceptorChain.proceed();
        }
    }

    @InterceptorOrder(1)
    protected static class OuterPayloadReplacingInterceptor extends PayloadReplacingInterceptor {
        protected OuterPayloadReplacingInterceptor(Function<Object, Object> replacement) {
            super(replacement);
        }
    }

    @InterceptorOrder(20)
    protected static class InnerPayloadReplacingInterceptor extends PayloadReplacingInterceptor {
        protected InnerPayloadReplacingInterceptor(Function<Object, Object> replacement) {
            super(replacement);
        }
    }

    /**
     * Replaces the payload, and flags while the rest of the {@link HandleQueuedMessage} chain runs, so an
     * acknowledgement made by the consumer afterwards can be told from one made inside the chain
     */
    @InterceptorOrder(1)
    protected static class OuterHandleChainTrackingInterceptor extends TestDurableQueuesInterceptor {
        private final AtomicBoolean inHandleChain;
        private final Object        replacementPayload;

        protected OuterHandleChainTrackingInterceptor(AtomicBoolean inHandleChain, Object replacementPayload) {
            this.inHandleChain = inHandleChain;
            this.replacementPayload = replacementPayload;
        }

        @Override
        public Void intercept(HandleQueuedMessage operation, InterceptorChain<HandleQueuedMessage, Void, DurableQueuesInterceptor> interceptorChain) {
            var message = operation.getMessage();
            operation.setMessage(message.withMessage(message.getMessage().withPayload(replacementPayload)));
            inHandleChain.set(true);
            try {
                return interceptorChain.proceed();
            } finally {
                inHandleChain.set(false);
            }
        }
    }

    /**
     * Acknowledges the message after the handler returned, inside the chain, and tells the consumer so through
     * {@link HandleQueuedMessage#acknowledgedWithHandler(boolean)}
     */
    @InterceptorOrder(20)
    protected static class InnerAcknowledgingInterceptor extends TestDurableQueuesInterceptor {
        private final Supplier<DurableQueues> durableQueues;
        final         List<Boolean>           acknowledgeResults = new CopyOnWriteArrayList<>();

        protected InnerAcknowledgingInterceptor(Supplier<DurableQueues> durableQueues) {
            this.durableQueues = durableQueues;
        }

        @Override
        public Void intercept(HandleQueuedMessage operation, InterceptorChain<HandleQueuedMessage, Void, DurableQueuesInterceptor> interceptorChain) {
            var result       = interceptorChain.proceed();
            var acknowledged = durableQueues.get().acknowledgeMessageAsHandled(operation.getMessage().getId());
            acknowledgeResults.add(acknowledged);
            operation.acknowledgedWithHandler(acknowledged);
            return result;
        }
    }


   protected static class RecordingQueuedMessageHandler implements QueuedMessageHandler {
        Consumer<Message>              functionLogic;
        ConcurrentLinkedQueue<Message> messages = new ConcurrentLinkedQueue<>();

        public RecordingQueuedMessageHandler() {
        }

        RecordingQueuedMessageHandler(Consumer<Message> functionLogic) {
            this.functionLogic = functionLogic;
        }

        @Override
        public void handle(QueuedMessage message) {
            messages.add(message.getMessage());
            if (functionLogic != null) {
                functionLogic.accept(message.getMessage());
            }
        }

       public ConcurrentLinkedQueue<Message> getMessages() {
           return messages;
       }
   }

}
