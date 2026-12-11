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

import com.zaxxer.hikari.*;
import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.persistence.*;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.EventStoreManagedUnitOfWorkFactory;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.types.*;
import dk.trustworks.essentials.components.foundation.causation.CausationContext;
import dk.trustworks.essentials.components.foundation.messaging.RedeliveryPolicy;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlCreateSchemaApplier;
import dk.trustworks.essentials.components.foundation.schema.*;
import dk.trustworks.essentials.components.foundation.types.*;
import dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueues;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFile;
import org.jdbi.v3.core.Jdbi;
import org.postgresql.ds.PGSimpleDataSource;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

import static dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateInstanceFactory.reflectionBasedAggregateRootFactory;
import static dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.*;
import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * E1 wired without Spring: a connection pool, the schema harness, the event log and its event store, the
 * {@link Account} aggregate and its {@link AccountView}, durable queues, and the workflow engine running
 * {@link ReconciliationImport} with its seven activities. Several instances can share one database: the queues and the
 * engine's leases divide the work.
 */
public final class ReconciliationApp implements AutoCloseable {
    private final Builder settings;

    private HikariDataSource                                          pool;
    private Jdbi                                                      jdbi;
    private EventStoreManagedUnitOfWorkFactory                        unitOfWorkFactory;
    private EventLog                                                  eventLog;
    private EventLogEventStore                                        eventStore;
    private StatefulAggregateRepository<String, AccountEvent, Account> accounts;
    private AccountView                                               accountView;
    private PostgresqlDurableQueues                                   durableQueues;
    private EventLogDurableWorkflows                                  workflows;

    private ReconciliationApp(Builder settings) {
        this.settings = settings;
    }

    public static Builder builder(String jdbcUrl, String username, String password) {
        return new Builder(jdbcUrl, username, password);
    }

    public synchronized ReconciliationApp start() throws SQLException {
        var config = new HikariConfig();
        config.setJdbcUrl(settings.jdbcUrl);
        config.setUsername(settings.username);
        config.setPassword(settings.password);
        config.setMaximumPoolSize(settings.maxPoolSize);
        pool = new HikariDataSource(config);
        jdbi = Jdbi.create(pool);
        new EssentialsSchemaHarness(new PostgresqlCreateSchemaApplier(jdbi), SchemaContext.empty(), List.of(new ReconciliationSchema())).apply();
        unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);

        var eventLogDataSource = new PGSimpleDataSource();
        eventLogDataSource.setUrl(settings.jdbcUrl);
        eventLogDataSource.setUser(settings.username);
        eventLogDataSource.setPassword(settings.password);
        var eventLogBuilder = EventLog.builder()
                                      .setDataSource(eventLogDataSource)
                                      .setSettings(EventLogSettings.defaults());
        if (settings.observer != null) eventLogBuilder.setObserver(settings.observer);
        eventLog = eventLogBuilder.build();
        eventLog.start();
        eventStore = new EventLogEventStore(eventLog, unitOfWorkFactory, EssentialsJSONEventSerializers.create(), new CausationRecordingMapper());
        eventStore.addAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE, String.class);
        accounts = StatefulAggregateRepository.from(eventStore, Account.AGGREGATE_TYPE, reflectionBasedAggregateRootFactory(), Account.class);
        accountView = new AccountView();
        accountView.start(eventLog);

        durableQueues = PostgresqlDurableQueues.builder()
                                               .setUnitOfWorkFactory(unitOfWorkFactory)
                                               .build();
        durableQueues.start();

        var registry = new WorkflowRegistry().register(new ReconciliationImport())
                                             .registerActivity(new ParseFileActivity(jdbi))
                                             .registerActivity(new MatchLinesActivity(jdbi))
                                             .registerActivity(new PreviewChunkActivity(accounts, unitOfWorkFactory))
                                             .registerActivity(new ApplyChunkActivity(accounts, unitOfWorkFactory,
                                                                                    eventStore.getAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE).tables.headTable()))
                                             .registerActivity(new EscalateActivity(jdbi))
                                             .registerActivity(new AwaitAccountViewActivity(jdbi))
                                             .registerActivity(new WriteReportActivity(unitOfWorkFactory));
        var engine = EventLogDurableWorkflows.builder()
                                             .setRegistry(registry)
                                             .setEventStore(eventStore)
                                             .setDurableQueues(durableQueues)
                                             .setRedeliveryPolicy(RedeliveryPolicy.fixedBackoff(Duration.ofMillis(100), 50));
        settings.engineCustomizer.accept(engine);
        workflows = engine.build();
        workflows.start();
        return this;
    }

    /**
     * Opens an account with its opening cash balance, and maps the counterparty's {@code externalRef} to it, in one unit
     * of work
     */
    public void openAccount(String accountId, String externalRef, BigDecimal openingCash) {
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            accounts.save(new Account(accountId, openingCash));
            uow.handle().createUpdate("INSERT INTO recon_account_directory (external_ref, account_id) VALUES (:ref, :id)")
               .bind("ref", externalRef)
               .bind("id", accountId)
               .execute();
        });
    }

    /**
     * An account to open with {@link #openAccounts(List)}
     */
    public record OpeningBalance(String accountId, String externalRef, BigDecimal openingCash) {}

    /**
     * Opens several accounts, and maps each counterparty's {@code externalRef} to its account, in one unit of work
     */
    public void openAccounts(List<OpeningBalance> openings) {
        requireNonNull(openings, "No openings provided");
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            var directory = uow.handle().prepareBatch("INSERT INTO recon_account_directory (external_ref, account_id) VALUES (:ref, :id)");
            for (var opening : openings) {
                accounts.save(new Account(opening.accountId(), opening.openingCash()));
                directory.bind("ref", opening.externalRef()).bind("id", opening.accountId()).add();
            }
            if (!openings.isEmpty()) directory.execute();
        });
    }

    /**
     * Step 1: stores the file and starts its import, in one unit of work. The file's sha256 is its id and the workflow
     * id's suffix, so uploading the same file twice starts one import.
     */
    public WorkflowId importFile(byte[] content) {
        requireNonNull(content, "No content provided");
        var sha256     = ReconciliationFile.sha256(content);
        var trailer    = ReconciliationFile.readTrailer(content);
        var workflowId = WorkflowId.of("recon-" + sha256);
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            int inserted = uow.handle().createUpdate("INSERT INTO recon_files (file_id, size_bytes, sha256, content) VALUES (:id, :size, :sha, :content) " +
                                                     "ON CONFLICT (file_id) DO NOTHING")
                              .bind("id", sha256)
                              .bind("size", (long) content.length)
                              .bind("sha", sha256)
                              .bind("content", content)
                              .execute();
            if (inserted == 1) {
                workflows.start(ReconciliationImport.class, workflowId, new ImportFile(sha256, content.length, sha256, trailer));
            }
        });
        return workflowId;
    }

    public void approve(WorkflowId id, String by) {
        workflows.signal(ReconciliationImport.class, id, new Approved(by));
    }

    public void reject(WorkflowId id, String by, String reason) {
        workflows.signal(ReconciliationImport.class, id, new Rejected(by, reason));
    }

    public Optional<WorkflowStatus> status(WorkflowId id) {
        return workflows.status(ReconciliationImport.class, id);
    }

    public record Report(String reportId, String workflowId, Outcome outcome, long chunksApplied, String chunksNotApplied, String note) {}

    public Optional<Report> report(String reportId) {
        return jdbi.withHandle(h -> h.createQuery("SELECT report_id, workflow_id, outcome, chunks_applied, chunks_not_applied, note FROM recon_reports WHERE report_id = :id")
                                     .bind("id", reportId)
                                     .map((rs, c) -> new Report(rs.getString(1), rs.getString(2), Outcome.valueOf(rs.getString(3)), rs.getLong(4),
                                                                rs.getString(5), rs.getString(6)))
                                     .findOne());
    }

    /**
     * The application's connection pool (the event log's reader and subscriptions use connections of their own)
     */
    public HikariDataSource pool() {
        return pool;
    }

    public Jdbi jdbi() {
        return jdbi;
    }

    public EventStoreManagedUnitOfWorkFactory unitOfWorkFactory() {
        return unitOfWorkFactory;
    }

    public EventLogDurableWorkflows workflows() {
        return workflows;
    }

    public StatefulAggregateRepository<String, AccountEvent, Account> accounts() {
        return accounts;
    }

    @Override
    public synchronized void close() {
        if (workflows != null) workflows.stop();
        if (durableQueues != null) durableQueues.stop();
        if (accountView != null) accountView.stop();
        if (eventLog != null) eventLog.stop();
        if (pool != null) pool.close();
        workflows = null;
        durableQueues = null;
        accountView = null;
        eventLog = null;
        pool = null;
    }

    public static final class Builder {
        private final String                                    jdbcUrl;
        private final String                                    username;
        private final String                                    password;
        private       int                                       maxPoolSize      = 16;
        private       EventLogObserver                          observer;
        private       Consumer<EventLogDurableWorkflows.Builder> engineCustomizer = b -> {
        };

        private Builder(String jdbcUrl, String username, String password) {
            this.jdbcUrl = requireNonNull(jdbcUrl, "No jdbcUrl provided");
            this.username = requireNonNull(username, "No username provided");
            this.password = requireNonNull(password, "No password provided");
        }

        public Builder maxPoolSize(int maxPoolSize) {
            this.maxPoolSize = maxPoolSize;
            return this;
        }

        public Builder observer(EventLogObserver observer) {
            this.observer = observer;
            return this;
        }

        /**
         * Applied to the engine's builder after the app's own settings
         */
        public Builder engine(Consumer<EventLogDurableWorkflows.Builder> customizer) {
            this.engineCustomizer = requireNonNull(customizer, "No customizer provided");
            return this;
        }

        public ReconciliationApp start() throws SQLException {
            return new ReconciliationApp(this).start();
        }
    }

    /**
     * Records the workflow step's causation on every account event, so an event can be traced to the step that wrote it
     */
    private static final class CausationRecordingMapper implements PersistableEventMapper {
        @Override
        public PersistableEvent map(Object aggregateId, AggregateEventStreamConfiguration configuration, Object event, EventOrder eventOrder) {
            return PersistableEvent.from(EventId.random(), configuration.aggregateType, aggregateId, EventTypeOrName.with(event.getClass()), event, eventOrder,
                                         EventRevision.of(1), new EventMetaData(), OffsetDateTime.now(), CausationContext.current().orElse(null),
                                         CorrelationId.random(), null);
        }
    }
}
