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

import com.zaxxer.hikari.HikariDataSource;
import dk.trustworks.essentials.components.boot.autoconfigure.workflows.DurableWorkflowsCustomizer;
import dk.trustworks.essentials.components.eventlog.EventLogObserver;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.persistence.EventLogDurableWorkflows;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import org.jdbi.v3.core.Jdbi;
import org.springframework.beans.factory.config.*;
import org.springframework.beans.factory.support.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.Ordered;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.function.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * One E1 node for the multi-node gates: {@link ReconciliationApplication} booted as its own Spring Boot context (the
 * starters, the application's beans and {@code application.yml}) with the test's settings applied as properties and
 * beans. Several nodes can share one database: the queues and the engine's leases divide the work. Each node has its
 * own context, pool, event log, queues and engine; nothing is shared between them in the JVM.
 */
public final class ReconciliationApp implements AutoCloseable {
    private final String                         nodeName;
    private final ConfigurableApplicationContext context;
    private final HikariDataSource               pool;
    private final ReconciliationImports          imports;

    private ReconciliationApp(String nodeName, ConfigurableApplicationContext context, HikariDataSource pool) {
        this.nodeName = nodeName;
        this.context = context;
        this.pool = requireNonNull(pool, "The node's context has no HikariDataSource");
        this.imports = context.getBean(ReconciliationImports.class);
    }

    public static Builder builder(String jdbcUrl, String username, String password) {
        return new Builder(jdbcUrl, username, password);
    }

    /** Opens an account with its opening cash balance, and maps the counterparty's {@code externalRef} to it */
    public void openAccount(String accountId, String externalRef, BigDecimal openingCash) {
        imports.openAccounts(List.of(new OpeningBalance(accountId, externalRef, openingCash)));
    }

    /** Opens several accounts, and maps each counterparty's {@code externalRef} to its account, in one unit of work */
    public void openAccounts(List<OpeningBalance> openings) {
        imports.openAccounts(openings);
    }

    /** Step 1: stores the file and starts its import, in one unit of work (see {@link ReconciliationImports#importFile}) */
    public WorkflowId importFile(byte[] content) {
        return imports.importFile(content);
    }

    public void approve(WorkflowId id, String by) {
        imports.approve(id, by);
    }

    public void reject(WorkflowId id, String by, String reason) {
        imports.reject(id, by, reason);
    }

    public Optional<WorkflowStatus> status(WorkflowId id) {
        return imports.status(id);
    }

    public Optional<Report> report(String reportId) {
        return imports.report(reportId);
    }

    /** The node's connection pool, shared by the application, the engine and the event log */
    public HikariDataSource pool() {
        return pool;
    }

    public Jdbi jdbi() {
        return context.getBean(Jdbi.class);
    }

    @SuppressWarnings("unchecked")
    public EventStoreUnitOfWorkFactory<? extends EventStoreUnitOfWork> unitOfWorkFactory() {
        return context.getBean(EventStoreUnitOfWorkFactory.class);
    }

    public EventLogDurableWorkflows workflows() {
        return context.getBean(EventLogDurableWorkflows.class);
    }

    @SuppressWarnings("unchecked")
    public StatefulAggregateRepository<String, AccountEvent, Account> accounts() {
        return context.getBean("accounts", StatefulAggregateRepository.class);
    }

    /**
     * @return the name this node's sessions carry as {@code application_name}
     */
    public String nodeName() {
        return nodeName;
    }

    /** Closes the node's context: stops the engine, the queues, the account view and the event log, then the pool */
    @Override
    public void close() {
        context.close();
    }

    public static final class Builder {
        private final String                                     jdbcUrl;
        private final String                                     username;
        private final String                                     password;
        private       Integer                                    maxPoolSize;
        private       String                                     nodeName           = "reconciliation";
        private       ReconciliationFaults                       faults             = ReconciliationFaults.NONE;
        private       UnaryOperator<DataSource>                  dataSources        = UnaryOperator.identity();
        private       Consumer<GenericApplicationContext>        extension          = c -> {
        };
        private       Duration                                   parseLeaseDuration;
        private       Duration                                   messageHandlingTimeout;
        private       Duration                                   maxClaimRefreshDuration;
        private       EventLogObserver                           observer;
        private       Consumer<EventLogDurableWorkflows.Builder> engineCustomizer   = b -> {
        };

        private Builder(String jdbcUrl, String username, String password) {
            this.jdbcUrl = requireNonNull(jdbcUrl, "No jdbcUrl provided");
            this.username = requireNonNull(username, "No username provided");
            this.password = requireNonNull(password, "No password provided");
        }

        /** The pool's size ({@code spring.datasource.hikari.maximum-pool-size}); {@code application.yml}'s unless set */
        public Builder maxPoolSize(int maxPoolSize) {
            this.maxPoolSize = maxPoolSize;
            return this;
        }

        /** Declared as the node's {@link EventLogObserver} bean, which the event-log starter gives the event log */
        public Builder observer(EventLogObserver observer) {
            this.observer = observer;
            return this;
        }

        /** Applied to the engine's builder after the application's own {@link DurableWorkflowsCustomizer}s */
        public Builder engine(Consumer<EventLogDurableWorkflows.Builder> customizer) {
            this.engineCustomizer = requireNonNull(customizer, "No customizer provided");
            return this;
        }

        /**
         * The node's name, sent as every session's {@code application_name}, so the database's views
         * ({@code pg_stat_activity}) tell the nodes sharing it apart; give each its own
         */
        public Builder nodeName(String nodeName) {
            this.nodeName = requireNonNull(nodeName, "No nodeName provided");
            return this;
        }

        /**
         * Test seam (package-private): where the fault gate places a crash; {@link ReconciliationFaults#NONE} by
         * default. Other than {@code NONE}, the parse, preview and apply activity beans are replaced by their
         * {@link FaultyActivities} subclasses
         */
        Builder faults(ReconciliationFaults faults) {
            this.faults = requireNonNull(faults, "No faults provided");
            return this;
        }

        /**
         * Test seam (package-private): wraps the node's {@link DataSource} bean, so the fault gate can make a node's
         * connection requests fail as after a crash. Unwrapped by default
         */
        Builder dataSources(UnaryOperator<DataSource> wrapper) {
            this.dataSources = requireNonNull(wrapper, "No wrapper provided");
            return this;
        }

        /**
         * Applied to the node's context before it refreshes. A deployment that ships a newer version of
         * {@link ReconciliationImport} registers it here as beans: a {@code WorkflowDefinitionRegistrar} and the
         * {@code WorkflowUpgrade} that moves running instances onto it; the engine starts new instances on the highest
         * registered version
         */
        public Builder registry(Consumer<GenericApplicationContext> extension) {
            this.extension = requireNonNull(extension, "No extension provided");
            return this;
        }

        /** {@code reconciliation.parse-lease-duration}; every node sharing a database must use the same value */
        public Builder parseLeaseDuration(Duration parseLeaseDuration) {
            this.parseLeaseDuration = requireNonNull(parseLeaseDuration, "No parseLeaseDuration provided");
            return this;
        }

        /**
         * {@code essentials.durable-queues.message-handling-timeout} and {@code max-claim-refresh-duration}: a crashed
         * node's claimed messages come back after the timeout; a live node keeps its claims fresh up to the maximum
         */
        public Builder queues(Duration messageHandlingTimeout, Duration maxClaimRefreshDuration) {
            this.messageHandlingTimeout = requireNonNull(messageHandlingTimeout, "No messageHandlingTimeout provided");
            this.maxClaimRefreshDuration = requireNonNull(maxClaimRefreshDuration, "No maxClaimRefreshDuration provided");
            return this;
        }

        /**
         * Boots the node. A refused start (the engine's missing-version check, say) closes the context and throws the
         * failure's root cause, the exception the refusing component threw
         */
        public ReconciliationApp start() {
            var properties = new ArrayList<String>();
            properties.add("RECONCILIATION_DB_URL=" + jdbcUrl);
            properties.add("RECONCILIATION_DB_USER=" + username);
            properties.add("RECONCILIATION_DB_PASSWORD=" + password);
            properties.add("RECONCILIATION_ACTIVITY_TOKEN_KEY=" + TOKEN_KEY);
            properties.add("spring.datasource.hikari.pool-name=" + nodeName);
            properties.add("spring.datasource.hikari.data-source-properties.ApplicationName=" + nodeName);
            if (maxPoolSize != null) properties.add("spring.datasource.hikari.maximum-pool-size=" + maxPoolSize);
            if (parseLeaseDuration != null) properties.add("reconciliation.parse-lease-duration=" + parseLeaseDuration);
            if (messageHandlingTimeout != null) {
                properties.add("essentials.durable-queues.message-handling-timeout=" + messageHandlingTimeout);
                properties.add("essentials.durable-queues.max-claim-refresh-duration=" + maxClaimRefreshDuration);
            }

            var dataSource = new DataSourceCapture(dataSources);
            var builder = new SpringApplicationBuilder(ReconciliationApplication.class)
                    .web(WebApplicationType.NONE)
                    .registerShutdownHook(false)
                    .properties(properties.toArray(String[]::new))
                    .initializers(context -> {
                        var generic = (GenericApplicationContext) context;
                        generic.registerBean("reconciliationAppDataSource", DataSourceCapture.class, () -> dataSource);
                        generic.registerBean("reconciliationAppEngineCustomizer", TestEngineCustomizer.class, () -> new TestEngineCustomizer(engineCustomizer));
                        if (observer != null) generic.registerBean("reconciliationAppObserver", EventLogObserver.class, () -> observer);
                        if (faults != ReconciliationFaults.NONE) {
                            generic.registerBean("reconciliationFaults", ReconciliationFaults.class, () -> faults);
                            generic.registerBean("reconciliationAppFaultyActivities", FaultyActivityDefinitions.class, FaultyActivityDefinitions::new);
                        }
                        extension.accept(generic);
                    });
            try {
                var context = builder.run();
                return new ReconciliationApp(nodeName, context, dataSource.pool);
            } catch (RuntimeException e) {
                throw rootCause(e);
            }
        }

        private static RuntimeException rootCause(RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            return root instanceof RuntimeException runtime ? runtime : e;
        }
    }

    /** One random activity-token key for every node in the JVM: nodes sharing a database must verify each other's tokens */
    private static final String TOKEN_KEY = generateTokenKey();

    private static String generateTokenKey() {
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /** Keeps the node's {@link HikariDataSource} for {@link #pool()} and replaces the bean with the test's wrapper */
    static final class DataSourceCapture implements BeanPostProcessor {
        private final UnaryOperator<DataSource> wrapper;
        private volatile HikariDataSource       pool;

        DataSourceCapture(UnaryOperator<DataSource> wrapper) {
            this.wrapper = wrapper;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof HikariDataSource hikari) {
                pool = hikari;
                return wrapper.apply(hikari);
            }
            return bean;
        }
    }

    /** The test's engine settings, applied after the application's own customizers */
    record TestEngineCustomizer(Consumer<EventLogDurableWorkflows.Builder> customizer) implements DurableWorkflowsCustomizer, Ordered {
        @Override
        public void customize(EventLogDurableWorkflows.Builder builder) {
            customizer.accept(builder);
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    /**
     * Replaces the component-scanned parse, preview and apply activity beans with their {@link FaultyActivities}
     * subclasses, constructed with the same beans plus the node's {@link ReconciliationFaults} bean. Runs after the
     * configuration classes are parsed, so the scanned definitions exist
     */
    static final class FaultyActivityDefinitions implements BeanDefinitionRegistryPostProcessor {
        private static final Map<Class<?>, Class<?>> REPLACEMENTS = Map.of(ParseFileActivity.class, FaultyActivities.FaultyParseFileActivity.class,
                                                                           PreviewChunkActivity.class, FaultyActivities.FaultyPreviewChunkActivity.class,
                                                                           ApplyChunkActivity.class, FaultyActivities.FaultyApplyChunkActivity.class);

        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) {
            var replaced = new HashSet<Class<?>>();
            for (var name : registry.getBeanDefinitionNames()) {
                var className = registry.getBeanDefinition(name).getBeanClassName();
                REPLACEMENTS.forEach((original, faulty) -> {
                    if (original.getName().equals(className)) {
                        registry.removeBeanDefinition(name);
                        var definition = new RootBeanDefinition(faulty);
                        definition.setAutowireMode(AbstractBeanDefinition.AUTOWIRE_CONSTRUCTOR);
                        registry.registerBeanDefinition(name, definition);
                        replaced.add(original);
                    }
                });
            }
            if (!replaced.equals(REPLACEMENTS.keySet())) {
                throw new IllegalStateException("Expected activity beans " + REPLACEMENTS.keySet() + " to replace, found " + replaced);
            }
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        }
    }
}
