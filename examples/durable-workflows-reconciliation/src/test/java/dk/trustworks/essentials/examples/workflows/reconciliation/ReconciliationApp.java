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
import dk.trustworks.essentials.components.eventlog.processor.*;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.*;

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

    /**
     * Starts every component. When one fails to start (the engine's missing-version check, say), the components
     * already started are stopped again before the failure is thrown, so a refused start leaves nothing running.
     */
    public synchronized ReconciliationApp start() throws SQLException {
        try {
            return startComponents();
        } catch (SQLException | RuntimeException e) {
            try {
                close();
            } catch (RuntimeException stopFailure) {
                e.addSuppressed(stopFailure);
            }
            throw e;
        }
    }

    private ReconciliationApp startComponents() throws SQLException {
        var config = new HikariConfig();
        config.setJdbcUrl(settings.jdbcUrl);
        config.setUsername(settings.username);
        config.setPassword(settings.password);
        config.setMaximumPoolSize(settings.maxPoolSize);
        config.addDataSourceProperty("ApplicationName", settings.nodeName);
        pool = new HikariDataSource(config);
        var appDataSource = settings.dataSources.apply(pool);
        jdbi = Jdbi.create(appDataSource);
        var jdbc = new JdbcTemplate(appDataSource);
        new EssentialsSchemaHarness(new PostgresqlCreateSchemaApplier(jdbi), SchemaContext.empty(), List.of(new ReconciliationSchema())).apply();
        unitOfWorkFactory = new EventStoreManagedUnitOfWorkFactory(jdbi);

        var eventLogDataSource = new PGSimpleDataSource();
        eventLogDataSource.setUrl(settings.jdbcUrl);
        eventLogDataSource.setUser(settings.username);
        eventLogDataSource.setPassword(settings.password);
        eventLogDataSource.setApplicationName(settings.nodeName);
        var wrappedEventLogDataSource = settings.dataSources.apply(eventLogDataSource);
        var eventLogBuilder = EventLog.builder()
                                      .setDataSource(wrappedEventLogDataSource)
                                      .setSettings(EventLogSettings.defaults());
        if (settings.observer != null) eventLogBuilder.setObserver(settings.observer);
        eventLog = eventLogBuilder.build();
        eventLog.start();
        eventStore = new EventLogEventStore(eventLog, unitOfWorkFactory, EssentialsJSONEventSerializers.create(), new CausationRecordingMapper());
        eventStore.addAggregateEventStreamConfiguration(Account.AGGREGATE_TYPE, String.class);
        accounts = StatefulAggregateRepository.from(eventStore, Account.AGGREGATE_TYPE, reflectionBasedAggregateRootFactory(), Account.class);
        // As under Spring: the view's page transaction is a Spring transaction, which its JdbcTemplate joins
        var pageTransactions = new SpringPageTransactions(new DataSourceTransactionManager(wrappedEventLogDataSource), wrappedEventLogDataSource);
        accountView = new AccountView(new EventLogProcessorDependencies(eventLog, EssentialsJSONEventSerializers.create(), pageTransactions),
                                      new JdbcTemplate(wrappedEventLogDataSource));
        accountView.start();

        var queuesBuilder = PostgresqlDurableQueues.builder()
                                                   .setUnitOfWorkFactory(unitOfWorkFactory);
        settings.queuesCustomizer.accept(queuesBuilder);
        durableQueues = queuesBuilder.build();
        durableQueues.start();

        var registry = new WorkflowRegistry().register(new ReconciliationImport(settings.parseLeaseDuration))
                                             .registerActivity(new MatchLinesActivity(jdbi))
                                             .registerActivity(new EscalateActivity(jdbc))
                                             .registerActivity(new AwaitAccountViewActivity(jdbc))
                                             .registerActivity(new WriteReportActivity(jdbc));
        if (settings.faults == ReconciliationFaults.NONE) {
            registry.registerActivity(new ParseFileActivity(jdbi))
                    .registerActivity(new PreviewChunkActivity(accounts, unitOfWorkFactory))
                    .registerActivity(new ApplyChunkActivity(accounts, unitOfWorkFactory, eventStore));
        } else {
            FaultyActivities.register(registry, new FaultyActivities.FaultyParseFileActivity(jdbi, settings.faults), ParseFileActivity.class, ParseFile.class);
            FaultyActivities.register(registry, new FaultyActivities.FaultyPreviewChunkActivity(accounts, unitOfWorkFactory, settings.faults),
                                      PreviewChunkActivity.class, PreviewChunk.class);
            FaultyActivities.register(registry, new FaultyActivities.FaultyApplyChunkActivity(accounts, unitOfWorkFactory, eventStore, settings.faults),
                                      ApplyChunkActivity.class, ApplyChunk.class);
        }
        settings.registryCustomizer.accept(registry);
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

    /**
     * @return the name this instance's sessions carry as {@code application_name}
     */
    public String nodeName() {
        return settings.nodeName;
    }

    /**
     * Stops the engine, the queues, the account view and the event log, then closes the pool. A component that fails
     * to stop does not keep the ones after it running: every stop is tried, and the first failure is thrown afterwards
     * with the others suppressed.
     */
    @Override
    public synchronized void close() {
        var failures = new ArrayList<RuntimeException>();
        stop(failures, () -> { if (workflows != null) workflows.stop(); });
        stop(failures, () -> { if (durableQueues != null) durableQueues.stop(); });
        stop(failures, () -> { if (accountView != null) accountView.stop(); });
        stop(failures, () -> { if (eventLog != null) eventLog.stop(); });
        stop(failures, () -> { if (pool != null) pool.close(); });
        workflows = null;
        durableQueues = null;
        accountView = null;
        eventLog = null;
        pool = null;
        if (!failures.isEmpty()) {
            var first = failures.getFirst();
            failures.stream().skip(1).forEach(first::addSuppressed);
            throw first;
        }
    }

    private static void stop(List<RuntimeException> failures, Runnable stop) {
        try {
            stop.run();
        } catch (RuntimeException e) {
            failures.add(e);
        }
    }

    public static final class Builder {
        private final String                                    jdbcUrl;
        private final String                                    username;
        private final String                                    password;
        private       int                                       maxPoolSize      = 16;
        private       String                                    nodeName         = "reconciliation";
        private       ReconciliationFaults                      faults           = ReconciliationFaults.NONE;
        private       UnaryOperator<DataSource>                 dataSources      = UnaryOperator.identity();
        private       Consumer<WorkflowRegistry>                registryCustomizer = r -> {
        };
        private       Duration                                  parseLeaseDuration = ActivityOptions.defaults().leaseDuration();
        private       Consumer<dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueuesBuilder> queuesCustomizer = b -> {
        };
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

        /**
         * The instance's name, sent as every session's {@code application_name}, so the database's views
         * ({@code pg_stat_activity}) tell the instances sharing it apart; give each its own
         */
        public Builder nodeName(String nodeName) {
            this.nodeName = requireNonNull(nodeName, "No nodeName provided");
            return this;
        }

        /**
         * Test seam (package-private): where the fault gate places a crash; {@link ReconciliationFaults#NONE} by default
         */
        Builder faults(ReconciliationFaults faults) {
            this.faults = requireNonNull(faults, "No faults provided");
            return this;
        }

        /**
         * Test seam (package-private): wraps the data sources the instance takes connections from (the pool and the
         * event log's), so the fault gate can make an instance's connection requests fail as after a crash. Unwrapped
         * by default
         */
        Builder dataSources(UnaryOperator<DataSource> wrapper) {
            this.dataSources = requireNonNull(wrapper, "No wrapper provided");
            return this;
        }

        /**
         * Applied to the workflow registry after the app's own registrations. A deployment that ships a newer version
         * of {@link ReconciliationImport} registers it here, with the {@code WorkflowUpgrade} that moves running
         * instances onto it; the engine starts new instances on the highest registered version
         */
        public Builder registry(Consumer<WorkflowRegistry> customizer) {
            this.registryCustomizer = requireNonNull(customizer, "No customizer provided");
            return this;
        }

        /**
         * How long a parse attempt may go without a heartbeat before another instance takes it over; the engine's
         * default lease (1 minute) unless set. Every instance sharing a database must use the same value
         */
        public Builder parseLeaseDuration(Duration parseLeaseDuration) {
            this.parseLeaseDuration = requireNonNull(parseLeaseDuration, "No parseLeaseDuration provided");
            return this;
        }

        /**
         * Applied to the durable queues' builder after the app's own settings
         */
        public Builder queues(Consumer<dk.trustworks.essentials.components.queue.postgresql.PostgresqlDurableQueuesBuilder> customizer) {
            this.queuesCustomizer = requireNonNull(customizer, "No customizer provided");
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
