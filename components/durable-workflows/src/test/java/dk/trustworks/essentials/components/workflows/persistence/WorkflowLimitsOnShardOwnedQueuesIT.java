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

import dk.trustworks.essentials.components.foundation.json.EssentialsObjectMappers;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.workflows.WorkflowRegistry;
import dk.trustworks.essentials.components.queue.shardowned.*;
import dk.trustworks.essentials.components.queue.shardowned.adapter.ShardOwnedDurableQueues;

import java.sql.SQLException;
import java.time.Duration;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link WorkflowLimitsIT} on the shard-owned queues. Their consumer applies neither the {@code RedeliveryPolicy}'s
 * {@code MessageDeliveryErrorHandler} nor the classic queues' permanent-error list, so a limit breach in a queued
 * transition is redelivered until the policy is used up and only then dead-lettered; the engine here gets a short
 * policy so that takes milliseconds.
 */
class WorkflowLimitsOnShardOwnedQueuesIT extends WorkflowLimitsIT {
    private static final int MAX_REDELIVERIES = 3;

    private OrderLifecycleOnShardOwnedQueuesIT.RegisteredMessageQueues queues;

    @Override
    protected DurableQueues createDurableQueues() throws SQLException {
        ShardOwnedSchema.recreate(pool);
        ShardOwnedSchema.registerQueue(pool, dk.trustworks.essentials.components.queue.shardowned.spi.QueueName.of(EventLogDurableWorkflows.queueName(PhaseFiveFlow.NAME).toString()), 2);
        queues = new OrderLifecycleOnShardOwnedQueuesIT.RegisteredMessageQueues(pool, "it-instance");
        var durableQueues = ShardOwnedDurableQueues.builder()
                                                   .setQueues(queues)
                                                   .setJsonSerializer(EssentialsObjectMappers.createJSONSerializer())
                                                   .setUnitOfWorkFactory(unitOfWorkFactory)
                                                   .setDataSource(pool)
                                                   .build();
        durableQueues.start();
        return durableQueues;
    }

    @Override
    protected EventLogDurableWorkflows startWorkflows(WorkflowRegistry registry, Consumer<EventLogDurableWorkflows.Builder> customizer) {
        return super.startWorkflows(registry, customizer.andThen(b -> b.setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(10), MAX_REDELIVERIES))));
    }

    @Override
    protected void assertRedeliveriesBeforeTheDeadLetter(QueuedMessage deadLetter) {
        assertThat(deadLetter.getRedeliveryAttempts()).as("redelivered until the policy was used up").isPositive().isLessThanOrEqualTo(MAX_REDELIVERIES);
    }

    @Override
    protected void stopQueues() {
        if (queues != null) {
            queues.close();
        }
    }
}
