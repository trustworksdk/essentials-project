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


package dk.trustworks.essentials.examples.workflows.reconciliation;

import dk.trustworks.essentials.components.boot.autoconfigure.workflows.*;
import dk.trustworks.essentials.components.eventlog.processor.EventLogAggregateEventStreamConfiguration;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.ConfigurableEventStore;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.PersistableEventMapper;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.time.Duration;

import static dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory;

/**
 * E1 as a Spring Boot application. The event-log starter provides the event log, its event store, the unit-of-work
 * factory and the view processors' lifecycle; the durable-workflows starter provides the engine, registers every
 * {@code @WorkflowActivity} bean (the seven activities in this package) and the definitions below. What is left here is
 * what is particular to E1: its tables, the {@link Account} aggregate, the causation mapper, the parse lease and the
 * redelivery policy. Several instances can share one database: the queues and the engine's leases divide the work.
 */
@SpringBootApplication
public class ReconciliationApplication {
    public static void main(String[] args) {
        SpringApplication.run(ReconciliationApplication.class, args);
    }

    /** E1's tables, applied by the schema harness with the starters' own */
    @Bean
    ReconciliationSchema reconciliationSchema() {
        return new ReconciliationSchema();
    }

    /** Replaces the starter's mapper, so every account event records the workflow step that wrote it */
    @Bean
    PersistableEventMapper persistableEventMapper() {
        return new CausationRecordingMapper();
    }

    @Bean
    StatefulAggregateRepository<String, AccountEvent, Account> accounts(ConfigurableEventStore<EventLogAggregateEventStreamConfiguration> eventStore) {
        eventStore.addAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE, String.class);
        return StatefulAggregateRepository.from(eventStore, Account.AGGREGATE_TYPE, reflectionBasedAggregateRootFactory(), Account.class);
    }

    /**
     * Registers {@link ReconciliationImport} with its parse lease: how long a parse attempt may go without a heartbeat
     * before another instance takes it over. Every instance sharing a database must use the same value
     */
    @Bean
    WorkflowDefinitionRegistrar reconciliationImport(@Value("${reconciliation.parse-lease-duration:PT1M}") Duration parseLeaseDuration) {
        return definitions -> definitions.register(new ReconciliationImport(parseLeaseDuration));
    }

    /**
     * A failed workflow transition or activity message is redelivered every 100 ms, up to 50 times. The starter has no
     * property for the engine's redelivery policy
     */
    @Bean
    DurableWorkflowsCustomizer redelivery() {
        return builder -> builder.setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 50));
    }
}
