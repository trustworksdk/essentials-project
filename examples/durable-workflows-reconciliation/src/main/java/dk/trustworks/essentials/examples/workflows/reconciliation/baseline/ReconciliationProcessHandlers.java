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

import dk.trustworks.essentials.components.eventlog.processor.EventLogEventStore;
import dk.trustworks.essentials.components.eventsourced.aggregates.stateful.StatefulAggregateRepository;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.transaction.*;
import dk.trustworks.essentials.components.foundation.messaging.MessageHandler;
import dk.trustworks.essentials.components.foundation.messaging.queue.*;
import dk.trustworks.essentials.components.foundation.postgresql.PostgresqlUtil;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.ChunkPreview;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Matched;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Parsed;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Trailer;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.WriteReport;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationSteps;
import dk.trustworks.essentials.examples.workflows.reconciliation.account.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.MalformedReconciliationFileException;
import org.jdbi.v3.core.Jdbi;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The hand-built E1 orchestration: one durable queue, one message per step, one handler per message. Every handler
 * runs in the unit of work the queue delivers the message in (the acknowledgement commits with it), locks the
 * process's event-log stream head row so the process has one writer at a time, loads the {@link ReconciliationProcess},
 * returns at once when the step is no longer due (a message can arrive twice: a stuck message is reset, an approval
 * races a timeout), does the step's work, records it on the process and queues the next step's message, which commits
 * with it. Timers (the approval escalation and expiry, the view poll) are messages queued with a delivery delay.
 */
public class ReconciliationProcessHandlers extends PatternMatchingQueuedMessageHandler {
    public static final QueueName QUEUE_NAME        = QueueName.of("recon-baseline");
    static final        int       MAX_VIEW_ATTEMPTS = 60;
    static final        Duration  VIEW_POLL         = Duration.ofSeconds(1);

    // ---- the queue's messages, one per step ----
    public record ParseFile(String importId, String fileId, String sha256) {}

    public record MatchLines(String importId) {}

    public record PreviewChunk(String importId, long chunk) {}

    public record ApprovalTimeout(String importId, boolean escalated) {}

    public record ApplyChunk(String importId, long chunk) {}

    public record AwaitView(String importId, int attempt) {}

    /** The approval timers: escalate after {@code escalateAfter}, expire {@code expireAfter} after the escalation */
    public record Timers(Duration escalateAfter, Duration expireAfter) {
        public static Timers defaults() {
            return new Timers(Duration.ofHours(4), Duration.ofHours(20));
        }
    }

    private final Jdbi                                                                       jdbi;
    private final EventStoreManagedUnitOfWorkFactory                                         unitOfWorkFactory;
    private final DurableQueues                                                              queues;
    private final StatefulAggregateRepository<String, ProcessEvent, ReconciliationProcess>   processes;
    private final StatefulAggregateRepository<String, AccountEvent, Account>                 accounts;
    private final RollbackOnlyPreviews                                                       previews;
    private final String                                                                     lockProcess;
    private final EventLogEventStore                                                               eventStore;
    private final Timers                                                                     timers;
    private final JdbcOperations                                                             jdbc;

    /** The handlers' collaborators, one record so the constructor stays narrow */
    record Wiring(Jdbi jdbi, JdbcOperations jdbc, EventStoreManagedUnitOfWorkFactory unitOfWorkFactory, DurableQueues queues,
                  StatefulAggregateRepository<String, ProcessEvent, ReconciliationProcess> processes,
                  StatefulAggregateRepository<String, AccountEvent, Account> accounts, RollbackOnlyPreviews previews,
                  String processHeadTable, EventLogEventStore eventStore, Timers timers) {}

    ReconciliationProcessHandlers(Wiring wiring) {
        this.jdbi = requireNonNull(wiring.jdbi(), "No jdbi provided");
        this.unitOfWorkFactory = requireNonNull(wiring.unitOfWorkFactory(), "No unitOfWorkFactory provided");
        this.queues = requireNonNull(wiring.queues(), "No queues provided");
        this.processes = requireNonNull(wiring.processes(), "No processes provided");
        this.accounts = requireNonNull(wiring.accounts(), "No accounts provided");
        this.previews = requireNonNull(wiring.previews(), "No previews provided");
        PostgresqlUtil.checkIsValidTableOrColumnName(wiring.processHeadTable());
        this.lockProcess = "SELECT aggregate_id FROM " + wiring.processHeadTable() + " WHERE aggregate_id = :id FOR UPDATE";
        this.eventStore = requireNonNull(wiring.eventStore(), "No eventStore provided");
        this.timers = requireNonNull(wiring.timers(), "No timers provided");
        this.jdbc = requireNonNull(wiring.jdbc(), "No jdbc provided");
    }

    // ---- step 2 ----
    @MessageHandler
    void on(ParseFile m) {
        inProcess(m.importId(), (uow, p) -> {
            if (p.status() != ReconciliationProcess.Status.PARSING) return;
            // Every batch of lines commits on its own: resume after the last committed line
            long from = jdbi.withHandle(h -> h.createQuery("SELECT coalesce(max(line_no) + 1, 0) FROM recon_staging_lines WHERE workflow_id = :wf")
                                              .bind("wf", m.importId()).mapTo(Long.class).one());
            try {
                p.fileParsed(ReconciliationSteps.parse(jdbi, m.importId(), m.fileId(), m.sha256(), from, next -> {}));
                queues.queueMessage(QUEUE_NAME, Message.of(new MatchLines(m.importId())));
            } catch (MalformedReconciliationFileException e) {
                p.fail(e.getMessage());   // parsing the same bytes again fails the same way: no retry
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    // ---- step 3 ----
    @MessageHandler
    void on(MatchLines m) {
        inProcess(m.importId(), (uow, p) -> {
            if (p.status() != ReconciliationProcess.Status.MATCHING) return;
            p.linesMatched(ReconciliationSteps.match(jdbi, m.importId()));
            for (long chunk = 0; chunk < p.chunkCount(); chunk++) {
                queues.queueMessage(QUEUE_NAME, Message.of(new PreviewChunk(m.importId(), chunk)));
            }
        });
    }

    // ---- steps 4 and 5 ----
    @MessageHandler
    void on(PreviewChunk m) {
        // The dry run runs before the process is locked, so chunks preview in parallel; only recording is serial
        var preview = previews.run(h -> ReconciliationSteps.preview(accounts, h, m.importId(), m.chunk()));
        inProcess(m.importId(), (uow, p) -> {
            if (!p.chunkPreviewed(preview) || !p.allPreviewed()) return;
            if (p.checksPass()) {
                p.startApply();
                queueApplies(p);
            } else {
                p.requestApproval();
                queues.queueMessage(QUEUE_NAME, Message.of(new ApprovalTimeout(m.importId(), false)), timers.escalateAfter());
            }
        });
    }

    // ---- step 6 ----
    @MessageHandler
    void on(ApprovalTimeout m) {
        inProcess(m.importId(), (uow, p) -> {
            if (p.status() != ReconciliationProcess.Status.AWAITING_APPROVAL) return;
            if (!m.escalated()) {
                if (!p.escalate()) return;
                ReconciliationSteps.escalate(jdbc, m.importId() + ":escalate", m.importId(), "approval pending for " + timers.escalateAfter());
                queues.queueMessage(QUEUE_NAME, Message.of(new ApprovalTimeout(m.importId(), true)), timers.expireAfter());
            } else {
                finish(uow, p, "report", rejected("not approved"));
            }
        });
    }

    /** The approver's command */
    boolean approve(String importId, String by) {
        return unitOfWorkFactory.withUnitOfWork(uow -> {
            lock(uow, importId);
            var p = processes.load(importId);
            if (!p.approve(by)) return false;
            queueApplies(p);
            return true;
        });
    }

    /** The approver's command */
    boolean reject(String importId, String by, String reason) {
        return unitOfWorkFactory.withUnitOfWork(uow -> {
            lock(uow, importId);
            var p = processes.load(importId);
            if (p.status() != ReconciliationProcess.Status.AWAITING_APPROVAL) return false;
            finish(uow, p, "report", rejected("not approved"));
            return true;
        });
    }

    // ---- step 7 ----
    @MessageHandler
    void on(ApplyChunk m) {
        inProcess(m.importId(), (uow, p) -> {
            if (!p.chunkOpen(m.chunk())) return;
            if (ReconciliationSteps.apply(accounts, eventStore, uow.handle(), m.importId(), m.chunk(), p.expectedEventOrders(m.chunk()))) {
                p.chunkApplied(m.chunk());
            } else {
                // Drift: preview again (rollback-only) and apply again, at most MAX_DRIFT_ROUNDS times
                var repreview = previews.run(h -> ReconciliationSteps.preview(accounts, h, m.importId(), m.chunk()));
                p.chunkDrifted(m.chunk(), repreview);
                if (p.chunkOpen(m.chunk())) queues.queueMessage(QUEUE_NAME, Message.of(new ApplyChunk(m.importId(), m.chunk())));
            }
            if (!p.allChunksResolved()) return;
            var report = p.report();
            if (report.outcome() == Outcome.APPLIED) {
                queues.queueMessage(QUEUE_NAME, Message.of(new AwaitView(m.importId(), 0)));
            } else {
                finish(uow, p, "report-partial", report);
            }
        });
    }

    // ---- steps 8 and 9 ----
    @MessageHandler
    void on(AwaitView m) {
        inProcess(m.importId(), (uow, p) -> {
            if (!p.allChunksResolved()) return;
            if (ReconciliationSteps.accountViewProgress(jdbc, m.importId()).behind() > 0) {
                if (m.attempt() + 1 >= MAX_VIEW_ATTEMPTS) {
                    p.fail("the account view did not catch up after " + MAX_VIEW_ATTEMPTS + " attempts");
                } else {
                    queues.queueMessage(QUEUE_NAME, Message.of(new AwaitView(m.importId(), m.attempt() + 1)), VIEW_POLL);
                }
                return;
            }
            finish(uow, p, "report", p.report());
        });
    }

    // ------------------------------------------------------------------------------------------------------------

    private void queueApplies(ReconciliationProcess p) {
        for (long chunk = 0; chunk < p.chunkCount(); chunk++) {
            queues.queueMessage(QUEUE_NAME, Message.of(new ApplyChunk(p.aggregateId(), chunk)));
        }
    }

    private void finish(EventStoreUnitOfWork uow, ReconciliationProcess p, String reportStep,
                        WriteReport report) {
        var reportId = p.aggregateId() + ":" + reportStep;
        // The report joins the unit of work's transaction: a JdbcTemplate over the unit of work's own connection
        var uowJdbc = new JdbcTemplate(new SingleConnectionDataSource(uow.handle().getConnection(), true));
        ReconciliationSteps.writeReport(uowJdbc, reportId, p.aggregateId(), report);
        p.finish(report.outcome(), reportId);
    }

    private void inProcess(String importId, BiConsumer<EventStoreUnitOfWork, ReconciliationProcess> step) {
        unitOfWorkFactory.usingUnitOfWork(uow -> {
            lock(uow, importId);
            step.accept(uow, processes.load(importId));
        });
    }

    private void lock(EventStoreUnitOfWork uow, String importId) {
        uow.handle().createQuery(lockProcess).bind("id", importId).mapTo(String.class).findOne();
    }

    @Override
    protected void handleUnmatchedMessage(QueuedMessage message) {
        throw new IllegalStateException("Unexpected message " + message.getPayload().getClass().getName());
    }

    /** The report of an import that was rejected, or not approved in time */
    private static WriteReport rejected(String note) {
        return new WriteReport(Outcome.REJECTED, 0, List.of(), note);
    }
}
