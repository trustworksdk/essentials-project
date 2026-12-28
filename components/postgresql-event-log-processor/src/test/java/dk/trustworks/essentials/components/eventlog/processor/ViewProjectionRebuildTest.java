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

package dk.trustworks.essentials.components.eventlog.processor;

import dk.trustworks.essentials.components.eventlog.*;
import dk.trustworks.essentials.components.eventlog.processor.test_data.Added;
import dk.trustworks.essentials.components.eventsourced.eventstore.postgresql.serializer.json.EssentialsJSONEventSerializers;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link ViewProjection#rebuild(ViewProjection.Truncate)} without a database. Against a subscription whose delivery
 * thread outlives its stop (a handler that ignores interrupts) the view must not be cleared under it, and a failed
 * rollback or restart must not hide why the rebuild failed.
 */
class ViewProjectionRebuildTest {
    private final List<String>  calls          = new CopyOnWriteArrayList<>();
    private final EventLogAdmin admin          = mock(EventLogAdmin.class);
    private final SQLException  restartFailure = new SQLException("subscribe failed");

    /** A handle whose stop() returns while the subscription keeps running */
    private SubscriptionHandle stillRunningAfterStop() {
        return (SubscriptionHandle) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SubscriptionHandle.class}, (proxy, method, args) -> switch (method.getName()) {
            case "isRunning" -> true;
            case "stop" -> {
                calls.add("stop");
                yield null;
            }
            default -> null;
        });
    }

    private PageTransactionSource recordingSource() {
        var connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> null);
        return () -> (PageTransactionSource.OpenPage) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PageTransactionSource.OpenPage.class},
                                                                             (proxy, method, args) -> switch (method.getName()) {
                                                                                 case "connection" -> connection;
                                                                                 case "rollbackOnly" -> false;
                                                                                 default -> {
                                                                                     calls.add(method.getName());
                                                                                     yield null;
                                                                                 }
                                                                             });
    }

    @Test
    void a_rebuild_whose_subscription_did_not_stop_refuses_instead_of_clearing_the_view_under_it() throws Exception {
        // rebuildStopped used to truncate right after the bounded stop, while the delivery thread could still apply pages
        var eventLog = EventLog.builder().setDataSource(new org.postgresql.ds.PGSimpleDataSource()).build();
        var projection = ViewProjection.builder("orders-view", "Orders")
                                       .on(Added.class, (event, context) -> { })
                                       .transactions(recordingSource())
                                       .seams(new ProcessorSeams(Set.of(), (log, definition, handler, source) -> stillRunningAfterStop()))
                                       .build(eventLog, EssentialsJSONEventSerializers.create());
        projection.start();

        assertThatThrownBy(() -> projection.rebuild(connection -> calls.add("truncate")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not stop");
        assertThat(calls).containsExactly("stop");
    }

    @Test
    void a_failed_restart_does_not_hide_why_the_rebuild_failed() throws SQLException {
        var projection     = startedProjectionWhoseRestartFails(recordingSource());
        var rebuildFailure = new SQLException("truncate failed");

        assertThatThrownBy(() -> projection.rebuild(connection -> {
            throw rebuildFailure;
        })).isSameAs(rebuildFailure).hasSuppressedException(restartFailure);

        assertThat(calls).containsExactly("stop", "rollback");
        assertThat(projection.isRunning()).isFalse();
    }

    @Test
    void a_failed_restart_after_a_successful_rebuild_is_thrown() throws SQLException {
        when(admin.reset(any(), anyLong(), any())).thenReturn(true);
        var projection = startedProjectionWhoseRestartFails(recordingSource());

        assertThatThrownBy(() -> projection.rebuild(connection -> calls.add("truncate"))).isSameAs(restartFailure);

        assertThat(calls).containsExactly("stop", "truncate", "commit");
        assertThat(projection.isRunning()).isFalse();
    }

    @Test
    void a_failed_rollback_does_not_hide_why_the_rebuild_failed() throws SQLException {
        var rollbackFailure = new IllegalStateException("rollback failed");
        var page            = mock(PageTransactionSource.OpenPage.class);
        when(page.connection()).thenReturn(mock(Connection.class));
        doThrow(rollbackFailure).when(page).rollback();
        var projection     = startedProjectionWhoseRestartFails(() -> page);
        var rebuildFailure = new SQLException("truncate failed");

        assertThatThrownBy(() -> projection.rebuild(connection -> {
            throw rebuildFailure;
        })).isSameAs(rebuildFailure).hasSuppressedException(rollbackFailure).hasSuppressedException(restartFailure);
    }

    /** A running projection whose first subscription stops when asked to, and whose every later subscribe throws {@link #restartFailure} */
    private ViewProjection startedProjectionWhoseRestartFails(PageTransactionSource source) throws SQLException {
        // EventLog is final: this module's default mock maker cannot mock it
        var eventLog = mock(EventLog.class, withSettings().mockMaker(MockMakers.INLINE));
        when(eventLog.admin()).thenReturn(admin);
        var running = new AtomicBoolean(true);
        var handle  = mock(SubscriptionHandle.class);
        when(handle.isRunning()).thenAnswer(invocation -> running.get());
        doAnswer(invocation -> {
            calls.add("stop");
            running.set(false);
            return null;
        }).when(handle).stop();
        var subscribed = new AtomicBoolean();
        return ViewProjection.builder("orders-view", "Orders")
                             .on(Added.class, (event, context) -> { })
                             .transactions(source)
                             .seams(new ProcessorSeams(Set.of(), (log, definition, handler, pages) -> {
                                 if (subscribed.getAndSet(true)) {
                                     throw restartFailure;
                                 }
                                 return handle;
                             }))
                             .build(eventLog, EssentialsJSONEventSerializers.create())
                             .start();
    }
}
