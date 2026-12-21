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

import dk.trustworks.essentials.components.foundation.json.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.test.messaging.queue.DurableQueuesIT;
import dk.trustworks.essentials.components.foundation.test.messaging.queue.test_data.*;
import dk.trustworks.essentials.components.foundation.transaction.spring.mongo.SpringMongoTransactionAwareUnitOfWorkFactory;
import dk.trustworks.essentials.components.foundation.transaction.spring.mongo.SpringMongoTransactionAwareUnitOfWorkFactory.SpringMongoTransactionAwareUnitOfWork;
import dk.trustworks.essentials.components.foundation.types.CorrelationId;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.mongodb.test.autoconfigure.DataMongoTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DataMongoTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SingleOperationTransactionMongoDurableQueuesIT extends DurableQueuesIT<MongoDurableQueues, SpringMongoTransactionAwareUnitOfWork, SpringMongoTransactionAwareUnitOfWorkFactory> {
    @Container
    static MongoDBContainer mongoDBContainer = new MongoDBContainer(EssentialsTestContainers.MONGO_IMAGE).withReplicaSet();

    @DynamicPropertySource
    static void setProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mongodb.uri", mongoDBContainer::getReplicaSetUrl);
    }

    @Autowired
    private MongoTemplate mongoTemplate;

    @Override
    protected JSONSerializer createJSONSerializer() {
        return EssentialsObjectMappers.createJSONSerializer();
    }

    @Override
    protected MongoDurableQueues createDurableQueues(SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory,
                                                     JSONSerializer jsonSerializer) {
        return MongoDurableQueues.builder()
                                  .setMongoTemplate(mongoTemplate)
                                  .setJsonSerializer(jsonSerializer)
                                  .setMessageHandlingTimeout(Duration.ofSeconds(5))
                                  // The claim heartbeat is opt-in: on here, so the timeout test's release() really
                                  // stands for a dead instance, and the whole suite runs with the heartbeat on
                                  .setMaxClaimRefreshDuration(Duration.ofSeconds(50))
                                  .build();
    }

    @Override
    protected SpringMongoTransactionAwareUnitOfWorkFactory createUnitOfWorkFactory() {
        return null;
    }

    @Override
    protected void resetQueueStorage(SpringMongoTransactionAwareUnitOfWorkFactory unitOfWorkFactory) {
        mongoTemplate.dropCollection(MongoDurableQueues.DEFAULT_DURABLE_QUEUES_COLLECTION_NAME);
    }

    @Test
    void test_SingleOperationTransaction() {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var addedMessageId = durableQueues.queueMessage(queueName, message1);

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);

        // And
        var nextMessage = durableQueues.getNextMessageReadyForDelivery(queueName);
        assertThat(nextMessage).isPresent();
        assertThat((CharSequence) nextMessage.get().getId()).isEqualTo(addedMessageId);
        assertThat(nextMessage.get().getMessage()).isEqualTo(message1);

        // Confirm the message is marked as being handled
        assertThat(durableQueues.getNextMessageReadyForDelivery(queueName)).isEmpty();

        // When
        durableQueues.acknowledgeMessageAsHandled(nextMessage.get().getId());

        // Then
        assertThat(durableQueues.getQueuedMessage(addedMessageId)).isEmpty();
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
    }

    @Test
    void test_SingleOperationTransaction_timeout_messages_gets_automatically_retried() throws InterruptedException {
        // Given
        var queueName = QueueName.of("TestQueue");

        var message1 = Message.of(new OrderEvent.OrderAdded(OrderId.random(), CustomerId.random(), 1234),
                                  MessageMetaData.of("correlation_id", CorrelationId.random(),
                                                     "trace_id", UUID.randomUUID().toString()));
        var addedMessageId = durableQueues.queueMessage(queueName, message1);

        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(1);

        // And
        var nextMessage = durableQueues.getNextMessageReadyForDelivery(queueName);
        assertThat(nextMessage).isPresent();
        assertThat((CharSequence) nextMessage.get().getId()).isEqualTo(addedMessageId);
        assertThat(nextMessage.get().getMessage()).isEqualTo(message1);

        // Confirm the message is marked as being handled
        assertThat(durableQueues.getNextMessageReadyForDelivery(queueName)).isEmpty();

        // When the instance holding the claim is gone: this suite turns the claim heartbeat on, so the live instance
        // keeps the claim alive - stop refreshing it, as a dead instance would
        assertThat(durableQueues.claimHeartbeat().isTracked(nextMessage.get().getId())).isTrue();
        durableQueues.claimHeartbeat().release(nextMessage.get().getId());
        Thread.sleep(5500);
        // Confirm the message can be acquired again as it has timed out
        var redeliveredMessage = durableQueues.getNextMessageReadyForDelivery(queueName);
        assertThat(redeliveredMessage).isPresent();
        assertThat((CharSequence) redeliveredMessage.get().getId()).isEqualTo(addedMessageId);
        assertThat(redeliveredMessage.get().getMessage()).isEqualTo(message1);

        // And
        durableQueues.acknowledgeMessageAsHandled(nextMessage.get().getId());

        // Then
        assertThat(durableQueues.getQueuedMessage(addedMessageId)).isEmpty();
        assertThat(durableQueues.getTotalMessagesQueuedFor(queueName)).isEqualTo(0);
    }

    @Override
    protected void interruptRunningHandlersAtOnceOnStop(MongoDurableQueues durableQueues) {
        durableQueues.setConsumerStopTimeout(Duration.ZERO);
    }
}
