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
import dk.trustworks.essentials.components.foundation.messaging.queue.DurableQueues;
import dk.trustworks.essentials.components.queue.shardowned.*;
import dk.trustworks.essentials.components.queue.shardowned.adapter.ShardOwnedDurableQueues;
import dk.trustworks.essentials.components.queue.shardowned.spi.*;

import java.sql.SQLException;
import java.time.Duration;
import java.util.*;

/**
 * E2 end to end on the shard-owned queue engine ({@code ShardOwnedDurableQueues}).
 */
class OrderLifecycleOnShardOwnedQueuesIT extends AbstractOrderLifecycleIT {
    private RegisteredMessageQueues queues;

    @Override
    protected DurableQueues createDurableQueues() throws SQLException {
        ShardOwnedSchema.recreate(pool);
        ShardOwnedSchema.registerQueue(pool, QueueName.of(EventLogDurableWorkflows.queueName(ORDER_LIFECYCLE).toString()), 2);
        queues = new RegisteredMessageQueues(pool, "it-instance");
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
    protected void stopQueues() {
        if (queues != null) {
            queues.close();
        }
    }

    /** As in postgresql-event-log-processor's EventLogPartitionedViewProcessorIT */
    private static final class RegisteredMessageQueues implements MessageQueues, AutoCloseable {
        private final javax.sql.DataSource                    dataSource;
        private final String                                  instanceId;
        private final Map<QueueName, PostgresqlMessageQueue> built = new LinkedHashMap<>();

        RegisteredMessageQueues(javax.sql.DataSource dataSource, String instanceId) {
            this.dataSource = dataSource;
            this.instanceId = instanceId;
        }

        @Override
        public synchronized List<QueueName> queueNames() throws SQLException {
            return ShardOwnedSchema.queueNames(dataSource);
        }

        @Override
        public synchronized Optional<MessageQueue> findQueue(QueueName queueName) throws SQLException {
            if (ShardOwnedSchema.resolve(dataSource, queueName).isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(built.computeIfAbsent(queueName, name -> PostgresqlMessageQueue.builder()
                                                                                              .setDataSource(dataSource)
                                                                                              .setQueueName(name)
                                                                                              .setInstanceId(instanceId)
                                                                                              .setSettings(ShardOwnerSettings.builder()
                                                                                                                             .setSweepInterval(Duration.ofMillis(100))
                                                                                                                             .setMaxSweepInterval(Duration.ofMillis(200))
                                                                                                                             .setLeaseTtl(Duration.ofSeconds(1))
                                                                                                                             .build())
                                                                                              .build()));
        }

        @Override
        public synchronized void close() {
            built.values().forEach(PostgresqlMessageQueue::close);
        }
    }
}
