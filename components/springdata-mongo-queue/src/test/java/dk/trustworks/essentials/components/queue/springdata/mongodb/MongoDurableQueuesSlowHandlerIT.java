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

package dk.trustworks.essentials.components.queue.springdata.mongodb;

import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.mongodb.test.autoconfigure.DataMongoTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/**
 * A handler that runs longer than {@code messageHandlingTimeout} on a live instance: is its message (or, for an
 * {@link OrderedMessage}, its key) ever in two handlers at once?
 * <p>
 * Recovery of a claimed message is time-based - the stuck-message reset takes back any claim whose
 * {@code deliveryTimestamp} is older than the timeout - so a running handler's claim must be kept alive by the
 * instance running it (the claim heartbeat). {@link MongoDurableQueues} has no centralized fetcher, so only the
 * traditional consumer is covered.
 */
@Testcontainers
@DataMongoTest
class MongoDurableQueuesSlowHandlerIT {
    private static final String    QUEUE_COLLECTION = "slow_handler_queue";
    private static final QueueName QUEUE            = QueueName.of("SlowHandlerQueue");
    private static final Duration  HANDLING_TIMEOUT = Duration.ofSeconds(1);
    /**
     * How long each handler blocks: three timeouts
     */
    private static final Duration  HANDLER_DURATION = HANDLING_TIMEOUT.multipliedBy(3);

    @Container
    static MongoDBContainer mongoDBContainer = new MongoDBContainer(EssentialsTestContainers.MONGO_IMAGE).withReplicaSet();

    @DynamicPropertySource
    static void setProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongoDBContainer::getReplicaSetUrl);
    }

    @Autowired
    private MongoTemplate mongoTemplate;

    private final List<MongoDurableQueues>   instances = new ArrayList<>();
    private final List<DurableQueueConsumer> consumers = new ArrayList<>();
    private final CountDownLatch             release   = new CountDownLatch(1);

    private final ConcurrentHashMap<String, AtomicInteger> inFlightPerMessageId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> inFlightPerKey       = new ConcurrentHashMap<>();
    private final AtomicInteger                            maxPerMessageId      = new AtomicInteger();
    private final AtomicInteger                            maxPerKey            = new AtomicInteger();
    private final List<String>                             deliveries           = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        mongoTemplate.dropCollection(QUEUE_COLLECTION);
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        consumers.forEach(DurableQueueConsumer::cancel);
        instances.forEach(MongoDurableQueues::stop);
        mongoTemplate.dropCollection(QUEUE_COLLECTION);
    }

    @Test
    void an_unordered_message_is_not_delivered_twice_at_once() {
        var queues = startInstance();
        consumers.add(consume(queues, 2));
        queues.queueMessage(QUEUE, Message.of("slow"));

        assertNoConcurrentDelivery(maxPerMessageId, "the same message");
    }

    @Test
    void two_messages_of_one_key_are_not_handled_at_once_across_two_instances() {
        // Two instances on one collection: a consumer keeps the keys its own threads have in flight out of its claims,
        // so the second delivery of a key can only come from another instance
        var first  = startInstance();
        var second = startInstance();
        consumers.add(consume(first, 2));
        consumers.add(consume(second, 2));
        first.queueMessage(QUEUE, OrderedMessage.of("slow-0", "key-1", 0));
        first.queueMessage(QUEUE, OrderedMessage.of("slow-1", "key-1", 1));

        assertNoConcurrentDelivery(maxPerKey, "the same key");
    }

    @Test
    void a_claim_refresh_with_one_claim_lost_refreshes_and_returns_only_the_claim_still_held() {
        // Heartbeat off, so only the refresh called here writes, and a long timeout so the reset takes nothing back
        var queues = MongoDurableQueues.builder()
                                       .setMongoTemplate(mongoTemplate)
                                       .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                       .setSharedQueueCollectionName(QUEUE_COLLECTION)
                                       .setMessageHandlingTimeout(Duration.ofMinutes(5))
                                       .setMaxClaimRefreshDuration(Duration.ZERO)
                                       .build();
        instances.add(queues);
        queues.start();
        queues.queueMessage(QUEUE, Message.of("held"));
        queues.queueMessage(QUEUE, Message.of("lost"));
        var held      = queues.getNextMessageReadyForDelivery(QUEUE).orElseThrow();
        var lost      = queues.getNextMessageReadyForDelivery(QUEUE).orElseThrow();
        var heldClaim = held.getDeliveryTimestamp().toInstant();
        var lostClaim = lost.getDeliveryTimestamp().toInstant();

        // Taken back and claimed again elsewhere: the document now carries another instance's delivery timestamp
        var reclaimedElsewhere = lostClaim.plusSeconds(7).truncatedTo(ChronoUnit.MILLIS);
        mongoTemplate.updateFirst(query(where("id").is(lost.getId())), new Update().set("deliveryTimestamp", reclaimedElsewhere),
                                 MongoDurableQueues.DurableQueuedMessage.class, QUEUE_COLLECTION);

        var now       = Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.MILLIS);
        var refreshed = queues.refreshClaims(Map.of(held.getId(), heldClaim, lost.getId(), lostClaim), now);

        assertThat(refreshed).containsExactly(held.getId());
        assertThat(deliveryTimestampOf(held.getId())).isEqualTo(now);
        assertThat(deliveryTimestampOf(lost.getId())).as("a claim this instance no longer holds is never extended").isEqualTo(reclaimedElsewhere);
    }

    private Instant deliveryTimestampOf(QueueEntryId id) {
        return mongoTemplate.findOne(query(where("id").is(id)), MongoDurableQueues.DurableQueuedMessage.class, QUEUE_COLLECTION).getDeliveryTimestamp().toInstant();
    }

    private void assertNoConcurrentDelivery(AtomicInteger max, String what) {
        Awaitility.waitAtMost(Duration.ofSeconds(10))
                  .pollInterval(Duration.ofMillis(10))
                  .until(() -> !deliveries.isEmpty());
        var started = Instant.now();
        try {
            // Long enough for at least two stuck-message reset checks past the first claim's timeout
            Awaitility.await()
                      .during(HANDLER_DURATION.minusMillis(200))
                      .atMost(HANDLER_DURATION)
                      .pollInterval(Duration.ofMillis(10))
                      .until(() -> max.get() <= 1);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // fall through to the assertion, which carries the evidence
        }
        System.out.printf("%n=== Deliveries (checked for %d ms) ===%n%s%n%n", Duration.between(started, Instant.now()).toMillis(), String.join("\n", deliveries));
        assertThat(max.get())
                .as("%s in two handlers at once, messageHandlingTimeout %s ms, handler %s ms. Deliveries:%n%s",
                    what, HANDLING_TIMEOUT.toMillis(), HANDLER_DURATION.toMillis(), String.join("\n", deliveries))
                .isLessThanOrEqualTo(1);
    }

    private MongoDurableQueues startInstance() {
        var queues = MongoDurableQueues.builder()
                                       .setMongoTemplate(mongoTemplate)
                                       .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                       .setSharedQueueCollectionName(QUEUE_COLLECTION)
                                       .setMessageHandlingTimeout(HANDLING_TIMEOUT)
                                       .setMaxClaimRefreshDuration(HANDLING_TIMEOUT.multipliedBy(10)) // the claim heartbeat is opt-in
                                       .build();
        instances.add(queues);
        queues.start();
        return queues;
    }

    private DurableQueueConsumer consume(MongoDurableQueues queues, int parallelConsumers) {
        var instance = instances.indexOf(queues);
        return queues.consumeFromQueue(ConsumeFromQueue.builder()
                                                       .setQueueName(QUEUE)
                                                       .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 3))
                                                       .setParallelConsumers(parallelConsumers)
                                                       .setPollingInterval(Duration.ofMillis(20))
                                                       .setQueueMessageHandler(queued -> handleSlowly(instance, queued))
                                                       .build());
    }

    private void handleSlowly(int instance, QueuedMessage queued) {
        var id  = queued.getId().toString();
        var key = queued.getMessage() instanceof OrderedMessage ordered ? ordered.getKey() : id;
        var nowInFlightForId  = inFlightPerMessageId.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
        var nowInFlightForKey = inFlightPerKey.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        maxPerMessageId.accumulateAndGet(nowInFlightForId, Math::max);
        maxPerKey.accumulateAndGet(nowInFlightForKey, Math::max);
        deliveries.add(String.format("%s instance=%d thread=%s id=%s key=%s payload=%s redeliveryAttempts=%d deliveryTs=%s inFlightForId=%d inFlightForKey=%d",
                                     Instant.now(), instance, Thread.currentThread().getName(), id, key, queued.getPayload(),
                                     queued.getRedeliveryAttempts(), queued.getDeliveryTimestamp(), nowInFlightForId, nowInFlightForKey));
        try {
            release.await(HANDLER_DURATION.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            inFlightPerMessageId.get(id).decrementAndGet();
            inFlightPerKey.get(key).decrementAndGet();
        }
    }
}
