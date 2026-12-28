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

package dk.trustworks.essentials.components.eventlog.migration;

import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.eventstream.*;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

import static dk.trustworks.essentials.components.eventlog.migration.MigrationMutant.*;
import static org.assertj.core.api.Assertions.*;

/**
 * An epoch copies only what can no longer change. A writer that
 * drew a value below {@code M} and commits after the epoch's start holds the epoch up until it ends.
 */
class MigrationEpochIT extends AbstractMigrationIT {
    private static final String TYPE = "Orders";

    /** @return the old rows missing from the event log after the held writer committed and a second epoch ran */
    private long epochAroundHeldWriter(MigrationMutant... mutants) throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 3, 5);
        var migration = migration(old);
        migration.prepare();
        migration.seams(mutants(mutants));
        var held = old.held(TYPE);
        held.awaitInserted();
        old.stream(TYPE, 2); // committed, above the held writer's value: M
        var epoch = CompletableFuture.supplyAsync(() -> {
            try {
                return migration.copyEpoch();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        await(epoch::isDone, Duration.ofSeconds(1));
        var finishedBeforeRelease = epoch.isDone();
        held.releaseAndJoin();
        var first = epoch.get(30, TimeUnit.SECONDS);
        assertThat(first.timedOut()).isFalse();
        if (mutants.length == 0) {
            assertThat(finishedBeforeRelease).as("the epoch waited for the older transaction").isFalse();
        }
        migration.copyEpoch();
        assertThat(migration.status(TYPE).orElseThrow().epochs()).isEqualTo(2);
        return queryLong("SELECT count(*) FROM " + old.table(TYPE)) - newCount(TYPE);
    }

    @Test
    void the_epoch_waits_for_a_writer_holding_a_value_below_M() throws Exception {
        assertThat(epochAroundHeldWriter()).isZero();
    }

    @Test
    void must_fail_epoch_EPOCH_WITHOUT_WAIT() throws Exception {
        assertThat(epochAroundHeldWriter(EPOCH_WITHOUT_WAIT)).as("the held writer's row, committed below the copied maximum").isEqualTo(1);
    }

    @Test
    void a_wait_timeout_copies_nothing_and_names_the_blocker() throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 2, 5);
        var migration = migration(CopySettings.defaults().withEpochWaitTimeout(Duration.ofMillis(300)), old);
        migration.prepare();
        var held = old.held(TYPE);
        held.awaitInserted();
        try {
            var report = migration.copyEpoch();
            assertThat(report.timedOut()).isTrue();
            assertThat(report.blockers()).isNotEmpty();
            assertThat(report.blockers().getFirst().transactionStart()).isNotNull();
            assertThat(report.rows()).isZero();
            assertThat(newCount(TYPE)).isZero();
            assertThat(migration.status(TYPE).orElseThrow().copiedThrough()).isZero();
            assertThat(migration.status(TYPE).orElseThrow().epochs()).isZero();
        } finally {
            held.releaseAndJoin();
        }
        assertThat(migration.copyEpoch().rows()).isEqualTo(11);
    }

    @Test
    void the_epoch_waits_for_a_prepared_two_phase_transaction_holding_a_value_below_M() throws Exception {
        // The barrier read only pg_stat_activity, which a prepared transaction leaves: the epoch copied through 12, and
        // the prepared append's 11, committed afterwards below copied_through, was never copied
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 2, 5);                                   // 1-10
        var migration = migration(CopySettings.defaults().withEpochWaitTimeout(Duration.ofMillis(300)), old);
        migration.prepare();
        old.prepared(TYPE, "migration-2pc");                       // 11, prepared, invisible
        old.stream(TYPE, 1);                                       // 12, committed
        try {
            var report = migration.copyEpoch();
            assertThat(report.timedOut()).as("the prepared transaction holds the epoch").isTrue();
            assertThat(report.blockers()).anySatisfy(blocker -> assertThat(blocker.applicationName()).contains("migration-2pc"));
            assertThat(report.rows()).isZero();
        } finally {
            try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
                statement.execute("COMMIT PREPARED 'migration-2pc'");
            }
        }
        assertThat(migration.copyEpoch().rows()).isEqualTo(12);
        assertThat(differingRows(old, TYPE, oldMax(old, TYPE))).isZero();
    }

    @Test
    void the_epoch_refuses_while_another_roles_transactions_are_hidden() throws Exception {
        // PostgreSQL redacts xact_start for another role's session: the epoch took the held append for no transaction, copied
        // past its global_order, and the append, committed afterwards below copied_through, was never copied
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 2, 5);                                   // 1-10
        migration(old).prepare();
        var held = old.held(TYPE);                                 // 11, in flight
        held.awaitInserted();
        old.stream(TYPE, 1);                                       // 12, committed
        execute("CREATE ROLE migrator LOGIN PASSWORD 'migrator'");
        try {
            execute("GRANT ALL ON SCHEMA public TO migrator");
            execute("GRANT ALL ON ALL TABLES IN SCHEMA public TO migrator");
            execute("GRANT ALL ON ALL SEQUENCES IN SCHEMA public TO migrator");
            var asMigrator = new PGSimpleDataSource();
            asMigrator.setUrl(postgres.getJdbcUrl());
            asMigrator.setUser("migrator");
            asMigrator.setPassword("migrator");
            var settings  = CopySettings.defaults().withEpochWaitTimeout(Duration.ofMillis(300));
            var migration = new Migration(new MigrationPlan(asMigrator, eventLog, List.of(SourceTable.of(TYPE, old.table(TYPE))), settings));

            assertThatThrownBy(migration::copyEpoch).isInstanceOf(IllegalStateException.class).hasMessageContaining("GRANT pg_read_all_stats TO migrator");
            assertThat(migration.status(TYPE).orElseThrow().copiedThrough()).isZero();
            assertThat(migration.preflight().planRefusals()).extracting(PreflightReport.Refusal::kind).containsExactly(PreflightReport.RefusalKind.SESSIONS_HIDDEN);

            // Membership of the other role shows its sessions too: the epoch sees the held append and waits for it
            execute("GRANT \"" + postgres.getUsername() + "\" TO migrator");
            assertThat(migration.preflight().passed()).as("no grant needed when nothing is hidden").isTrue();
            assertThat(migration.copyEpoch().blockers()).as("seen as a member of the old engine's role").isNotEmpty();
            execute("REVOKE \"" + postgres.getUsername() + "\" FROM migrator");

            execute("GRANT pg_read_all_stats TO migrator");
            assertThat(migration.copyEpoch().blockers()).as("seen with pg_read_all_stats").isNotEmpty();
            held.releaseAndJoin();
            assertThat(migration.copyEpoch().rows()).isEqualTo(12);
            assertThat(differingRows(old, TYPE, oldMax(old, TYPE))).isZero();
        } finally {
            held.releaseAndJoin();
            execute("DROP OWNED BY migrator");
            execute("DROP ROLE migrator");
        }
    }

    @Test
    void the_epoch_refuses_while_a_session_with_track_activities_off_has_an_append_in_flight() throws Exception {
        // Such a session reports no xact_start, not even to a superuser: the epoch took the held append for no transaction
        // and copied past its global_order
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 2, 5);                                   // 1-10
        var migration = migration(old);
        migration.prepare();
        var role = "\"" + postgres.getUsername() + "\"";
        execute("ALTER ROLE " + role + " SET track_activities = off");
        HeldWriter held;
        try {
            held = old.held(TYPE);                                 // 11, in flight
            held.awaitInserted();
        } finally {
            execute("ALTER ROLE " + role + " RESET track_activities");
        }
        try {
            old.stream(TYPE, 1);                                   // 12, committed
            assertThatThrownBy(migration::copyEpoch).isInstanceOf(IllegalStateException.class)
                                                    .hasMessageContaining("track_activities")
                                                    .hasMessageContaining("roles: " + postgres.getUsername())
                                                    .hasMessageNotContaining("GRANT");
            assertThat(migration.status(TYPE).orElseThrow().copiedThrough()).isZero();
            assertThat(migration.preflight().planRefusals()).extracting(PreflightReport.Refusal::kind).containsExactly(PreflightReport.RefusalKind.SESSIONS_HIDDEN);
        } finally {
            held.releaseAndJoin();
        }
        assertThat(migration.copyEpoch().rows()).isEqualTo(12);
        assertThat(differingRows(old, TYPE, oldMax(old, TYPE))).isZero();
    }

    @Test
    void preflight_refuses_a_transaction_begun_before_its_session_turned_track_activities_on() throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        try (var session = dataSource.getConnection(); var statement = session.createStatement()) {
            statement.execute("SET track_activities = off");
            session.setAutoCommit(false);
            statement.execute("SELECT 1");
            statement.execute("SET track_activities = on");
            assertThat(migration(old).preflight().planRefusals()).extracting(PreflightReport.Refusal::kind).containsExactly(PreflightReport.RefusalKind.SESSIONS_HIDDEN);
            session.commit();
            assertThat(migration(old).preflight().passed()).isTrue();
        }
    }

    @Test
    void the_epoch_refuses_when_a_transaction_it_waits_for_turns_track_activities_off() throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 2, 5);
        var migration = migration(CopySettings.defaults().withEpochWaitTimeout(Duration.ofSeconds(20)), old);
        migration.prepare();
        try (var session = dataSource.getConnection(); var statement = session.createStatement()) {
            session.setAutoCommit(false);
            statement.execute("SELECT 1");
            var epoch = CompletableFuture.supplyAsync(() -> {
                try {
                    return migration.copyEpoch();
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            // The epoch's connection has asked for older transactions at least once
            await(() -> queryLong("SELECT count(*) FROM pg_stat_activity WHERE pid <> pg_backend_pid() AND query LIKE '%pg_prepared_xacts%'") > 0, Duration.ofSeconds(10));
            statement.execute("SET track_activities = off");
            assertThatThrownBy(() -> epoch.get(30, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class).hasMessageContaining("track_activities");
            session.rollback();
        }
        assertThat(migration.status(TYPE).orElseThrow().copiedThrough()).isZero();
    }

    @Test
    void the_throttle_holds_the_copy_rate() throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 10, 10);
        var migration = migration(CopySettings.defaults().withBatchSize(10).withMaxEventsPerSecond(200), old);
        migration.prepare();
        var report = migration.copyEpoch();
        assertThat(report.rows()).isEqualTo(100);
        assertThat(report.copyTime()).isGreaterThanOrEqualTo(Duration.ofMillis(450)); // 100 rows at 200/s
        assertThat(differingRows(old, TYPE, oldMax(old, TYPE))).isZero();
    }

    @Test
    void epochs_converge_and_a_rerun_copies_nothing_new() throws Exception {
        var old = new OldEngine(IdentifierColumnType.TEXT, JSONColumnType.JSONB, TYPE);
        old.streams(TYPE, 4, 5);
        var migration = migration(old);
        migration.prepare();
        assertThat(migration.copyEpoch().rows()).isEqualTo(20);
        old.streams(TYPE, 1, 3);
        var second = migration.copyEpoch();
        assertThat(second.rows()).isEqualTo(3);
        assertThat(second.types().getFirst().from()).isEqualTo(second.types().getFirst().to() - 3);
        assertThat(migration.copyEpoch().rows()).isZero();
        assertThat(differingRows(old, TYPE, oldMax(old, TYPE))).isZero();
        assertHeadsConsistent(TYPE);
    }
}
