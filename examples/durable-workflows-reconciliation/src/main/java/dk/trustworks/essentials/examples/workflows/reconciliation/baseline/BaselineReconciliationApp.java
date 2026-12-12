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

package dk.trustworks.essentials.examples.workflows.reconciliation.baseline;

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.*;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.messaging.queue.operations.ConsumeFromQueue;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlCreateSchemaApplier;
import dk.trustworks.essentials.components.foundation.schema.*;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.components.queue.postgresql.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Trailer;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationSchema;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFile;
import org.jdbi.v3.core.Jdbi;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.function.*;

import static dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E1 built by hand with today's Essentials tools, as a baseline to compare the durable-workflows version with: the same
 * pool, schema, event log, {@link Account} aggregate and {@link AccountView} as {@code ReconciliationApp}, plus the
 * {@link ReconciliationProcess} aggregate and the {@link ReconciliationProcessHandlers} consuming one durable queue.
 * Several instances may share one database: the queue divides the messages, and the process head row lock gives each
 * import one writer at a time.
 */
public final class BaselineReconciliationApp implements AutoCloseable {
    private final Builder settings;

    private HikariDataSource                                                          pool;
    private Jdbi                                                                      jdbi;
    private EventStoreManagedUnitOfWorkFactory                                        unitOfWorkFactory;
    private EventLog                                                                  eventLog;
    private StatefulAggregateRepository<String, AccountEvent, Account>                accounts;
    private StatefulAggregateRepository<String, ProcessEvent, ReconciliationProcess>  processes;
    private AccountView                                                               accountView;
    private PostgresqlDurableQueues                                                   durableQueues;
    private ReconciliationProcessHandlers                                             handlers;

    private BaselineReconciliationApp(Builder settings) {
        this.settings = settings;
    }

    public static Builder builder(String jdbcUrl, String username, String password) {
        return new Builder(jdbcUrl, username, password);
    }

    private BaselineReconciliationApp start() throws SQLException {
        try {
            var config = new HikariConfig();
            config.setJdbcUrl(settings.jdbcUrl);
            config.setUsername(settings.username);
            config.setPassword(settings.password);
            config.setMaximumPoolSize(16);
            config.addDataSourceProperty("ApplicationName", settings.nodeName);
            pool = new HikariDataSource(config);
            var appDataSource = settings.dataSources.apply(pool);
            jdbi = Jdbi.create(appDataSource);
            new EssentialsSchemaHarness(new PostgresqlCreateSchemaApplier(jdbi), SchemaContext.empty(), List.of(new ReconciliationSchema())).apply();
            unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);

            var eventLogDataSource = new PGSimpleDataSource();
            eventLogDataSource.setUrl(settings.jdbcUrl);
            eventLogDataSource.setUser(settings.username);
            eventLogDataSource.setPassword(settings.password);
            eventLogDataSource.setApplicationName(settings.nodeName);
            var wrappedEventLogDataSource = settings.dataSources.apply(eventLogDataSource);
            eventLog = EventLog.builder().setDataSource(wrappedEventLogDataSource).setSettings(EventLogSettings.defaults()).build();
            eventLog.start();
            var eventStore = new EventLogEventStore(eventLog, unitOfWorkFactory, EssentialsJSONEventSerializers.create(), BaselineReconciliationApp::persistable);
            var previews   = new RollbackOnlyPreviews(unitOfWorkFactory);
            eventStore.addEventStoreInterceptor(previews);
            eventStore.addAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE, String.class);
            eventStore.addAggregateEventStreamConfiguration(ReconciliationProcess.AGGREGATE_TYPE, String.class);
            accounts = StatefulAggregateRepository.from(eventStore, Account.AGGREGATE_TYPE, reflectionBasedAggregateRootFactory(), Account.class);
            processes = StatefulAggregateRepository.from(eventStore, ReconciliationProcess.AGGREGATE_TYPE, reflectionBasedAggregateRootFactory(), ReconciliationProcess.class);
            // The view's page transaction is a Spring transaction on the event log's data source; its JdbcTemplate joins it
            var pageTransactions = new SpringPageTransactions(new DataSourceTransactionManager(wrappedEventLogDataSource), wrappedEventLogDataSource);
            accountView = new AccountView(new EventLogProcessorDependencies(eventLog, EssentialsJSONEventSerializers.create(), pageTransactions),
                                          new JdbcTemplate(wrappedEventLogDataSource));
            accountView.start();

            var queuesBuilder = PostgresqlDurableQueues.builder().setUnitOfWorkFactory(unitOfWorkFactory);
            settings.queuesCustomizer.accept(queuesBuilder);
            durableQueues = queuesBuilder.build();
            durableQueues.start();
            handlers = settings.handlers.apply(new ReconciliationProcessHandlers.Wiring(
                    jdbi, new JdbcTemplate(appDataSource), unitOfWorkFactory, durableQueues, processes, accounts, previews,
                    eventStore.getAggregateEventStreamConfiguration(ReconciliationProcess.AGGREGATE_TYPE).tables.headTable(),
                    eventStore.getAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE).tables.headTable(),
                    settings.timers));
            durableQueues.consumeFromQueue(ConsumeFromQueue.builder()
                                                           .setQueueName(ReconciliationProcessHandlers.QUEUE_NAME)
                                                           .setConsumerName(settings.nodeName)
                                                           .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 50))
                                                           .setParallelConsumers(8)
                                                           .setQueueMessageHandler(handlers)
                                                           .build());
            return this;
        } catch (SQLException | RuntimeException e) {
            try {
                close();
            } catch (RuntimeException stopFailure) {
                e.addSuppressed(stopFailure);
            }
            throw e;
        }
    }

    /** Opens several accounts, and maps each counterparty's {@code externalRef} to its account, in one unit of work */
    public void openAccounts(Map<String, String> accountIdByExternalRef, BigDecimal openingCash) {
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            var directory = uow.handle().prepareBatch("INSERT INTO recon_account_directory (external_ref, account_id) VALUES (:ref, :id)");
            accountIdByExternalRef.forEach((ref, id) -> {
                accounts.save(new Account(id, openingCash));
                directory.bind("ref", ref).bind("id", id).add();
            });
            if (!accountIdByExternalRef.isEmpty()) directory.execute();
        });
    }

    /**
     * Step 1: stores the file, creates its process and queues its first step, in one unit of work. The file's sha256 is
     * its id and the process id's suffix, so uploading the same file twice starts one import.
     */
    public String importFile(byte[] content) {
        requireNonNull(content, "No content provided");
        var sha256   = ReconciliationFile.sha256(content);
        Trailer trailer = ReconciliationFile.readTrailer(content);
        var importId = "recon-" + sha256;
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            int inserted = uow.handle().createUpdate("INSERT INTO recon_files (file_id, size_bytes, sha256, content) VALUES (:id, :size, :sha, :content) " +
                                                     "ON CONFLICT (file_id) DO NOTHING")
                              .bind("id", sha256)
                              .bind("size", (long) content.length)
                              .bind("sha", sha256)
                              .bind("content", content)
                              .execute();
            if (inserted == 1) {
                processes.save(new ReconciliationProcess(importId, sha256, sha256, trailer));
                durableQueues.queueMessage(ReconciliationProcessHandlers.QUEUE_NAME, Message.of(new ReconciliationProcessHandlers.ParseFile(importId, sha256, sha256)));
            }
        });
        return importId;
    }

    /** @return false when the import is not waiting for approval (already decided, expired, or not there yet) */
    public boolean approve(String importId, String by) {
        return handlers.approve(importId, by);
    }

    public boolean reject(String importId, String by, String reason) {
        return handlers.reject(importId, by, reason);
    }

    /** The process as its events leave it; empty for an unknown import */
    public Optional<ReconciliationProcess> process(String importId) {
        return unitOfWorkFactory.withUnitOfWork(uow -> processes.tryLoad(importId));
    }

    public Jdbi jdbi() {
        return jdbi;
    }

    public HikariDataSource pool() {
        return pool;
    }

    public String nodeName() {
        return settings.nodeName;
    }

    @Override
    public synchronized void close() {
        var failures = new ArrayList<RuntimeException>();
        for (Runnable stop : List.<Runnable>of(() -> { if (durableQueues != null) durableQueues.stop(); },
                                               () -> { if (accountView != null) accountView.stop(); },
                                               () -> { if (eventLog != null) eventLog.stop(); },
                                               () -> { if (pool != null) pool.close(); })) {
            try {
                stop.run();
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        durableQueues = null;
        accountView = null;
        eventLog = null;
        pool = null;
        if (!failures.isEmpty()) {
            failures.stream().skip(1).forEach(failures.getFirst()::addSuppressed);
            throw failures.getFirst();
        }
    }

    private static PersistableEvent persistable(Object aggregateId, AggregateEventStreamConfiguration configuration, Object event, EventOrder eventOrder) {
        return PersistableEvent.from(EventId.random(), configuration.aggregateType, aggregateId, EventTypeOrName.with(event.getClass()), event, eventOrder,
                                     EventRevision.of(1), new EventMetaData(), OffsetDateTime.now(), CausationContext.current().orElse(null),
                                     CorrelationId.random(), null);
    }

    public static final class Builder {
        private final String                                   jdbcUrl;
        private final String                                   username;
        private final String                                   password;
        private       String                                   nodeName         = "recon-baseline";
        private       ReconciliationProcessHandlers.Timers     timers           = ReconciliationProcessHandlers.Timers.defaults();
        private       Function<ReconciliationProcessHandlers.Wiring, ReconciliationProcessHandlers> handlers = ReconciliationProcessHandlers::new;
        private       UnaryOperator<DataSource>                dataSources      = UnaryOperator.identity();
        private       Consumer<PostgresqlDurableQueuesBuilder> queuesCustomizer = b -> {
        };

        private Builder(String jdbcUrl, String username, String password) {
            this.jdbcUrl = requireNonNull(jdbcUrl, "No jdbcUrl provided");
            this.username = requireNonNull(username, "No username provided");
            this.password = requireNonNull(password, "No password provided");
        }

        /** The instance's name, sent as every session's {@code application_name} */
        public Builder nodeName(String nodeName) {
            this.nodeName = requireNonNull(nodeName, "No nodeName provided");
            return this;
        }

        /** The approval escalation and expiry delays (4 h and 20 h more by default) */
        public Builder timers(ReconciliationProcessHandlers.Timers timers) {
            this.timers = requireNonNull(timers, "No timers provided");
            return this;
        }

        public Builder queues(Consumer<PostgresqlDurableQueuesBuilder> customizer) {
            this.queuesCustomizer = requireNonNull(customizer, "No customizer provided");
            return this;
        }

        /** Test seam (package-private): builds the queue's handlers, so a fault test can subclass them */
        Builder handlers(Function<ReconciliationProcessHandlers.Wiring, ReconciliationProcessHandlers> factory) {
            this.handlers = requireNonNull(factory, "No factory provided");
            return this;
        }

        /** Test seam (package-private): wraps the data sources, so a fault test can make a crashed node's requests fail */
        Builder dataSources(UnaryOperator<DataSource> wrapper) {
            this.dataSources = requireNonNull(wrapper, "No wrapper provided");
            return this;
        }

        public BaselineReconciliationApp start() throws SQLException {
            return new BaselineReconciliationApp(this).start();
        }
    }
}
