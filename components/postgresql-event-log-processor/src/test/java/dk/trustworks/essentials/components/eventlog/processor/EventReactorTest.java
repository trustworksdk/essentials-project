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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link EventReactor#reset(StartFrom)} without a database, when it resets nothing: a reactor that ran runs again. Where a
 * successful reset resumes is {@link EventReactorIT}'s.
 */
class EventReactorTest {
    // EventLog is final: this module's default mock maker cannot mock it
    private final EventLog      eventLog = mock(EventLog.class, withSettings().mockMaker(MockMakers.INLINE));
    private final EventLogAdmin admin    = mock(EventLogAdmin.class);
    private SQLException        subscribeFailure;
    private int                 subscribed;
    private EventReactor        reactor;

    @BeforeEach
    void startReactor() throws SQLException {
        when(eventLog.admin()).thenReturn(admin);
        reactor = EventReactor.builder("order-notifier", "Orders")
                              .on(Added.class, event -> { })
                              .seams(new ProcessorSeams(Set.of(), (log, definition, handler, source) -> subscribe()))
                              .build(eventLog, EssentialsJSONEventSerializers.create());
        reactor.start();
    }

    @Test
    void a_running_reactor_runs_again_after_its_reset_failed() throws SQLException {
        var failure = new SQLException("reset failed");
        when(admin.reset(any(), anyLong())).thenThrow(failure);

        assertThatThrownBy(() -> reactor.reset(StartFrom.globalOrder(1))).isSameAs(failure);

        assertThat(subscribed).isEqualTo(2);
        assertThat(reactor.isRunning()).isTrue();
    }

    @Test
    void a_running_reactor_runs_again_after_the_head_could_not_be_read() throws SQLException {
        var failure = new SQLException("reading the row failed");
        when(admin.subscription(any())).thenThrow(failure);

        assertThatThrownBy(() -> reactor.reset(StartFrom.head())).isSameAs(failure);

        assertThat(subscribed).isEqualTo(2);
        assertThat(reactor.isRunning()).isTrue();
    }

    @Test
    void a_running_reactor_runs_again_after_a_reset_to_the_head_found_no_progress_row() throws SQLException {
        when(admin.subscription(any())).thenReturn(Optional.empty());

        assertThat(reactor.reset(StartFrom.head())).isFalse();

        assertThat(subscribed).isEqualTo(2);
        assertThat(reactor.isRunning()).isTrue();
    }

    @Test
    void a_stopped_reactor_stays_stopped_after_its_reset_failed() throws SQLException {
        reactor.stop();
        when(admin.reset(any(), anyLong())).thenThrow(new SQLException("reset failed"));

        assertThatThrownBy(() -> reactor.reset(StartFrom.globalOrder(1))).hasMessage("reset failed");

        assertThat(subscribed).isEqualTo(1);
        assertThat(reactor.isRunning()).isFalse();
    }

    @Test
    void a_failed_restart_does_not_hide_why_the_reset_failed() throws SQLException {
        var failure = new SQLException("reset failed");
        when(admin.reset(any(), anyLong())).thenThrow(failure);
        subscribeFailure = new SQLException("subscribe failed");

        assertThatThrownBy(() -> reactor.reset(StartFrom.globalOrder(1))).isSameAs(failure).hasSuppressedException(subscribeFailure);

        assertThat(reactor.isRunning()).isFalse();
    }

    /** A subscription that runs until it is stopped */
    private SubscriptionHandle subscribe() throws SQLException {
        if (subscribeFailure != null) {
            throw subscribeFailure;
        }
        subscribed++;
        var running = new AtomicBoolean(true);
        var handle  = mock(SubscriptionHandle.class);
        when(handle.isRunning()).thenAnswer(invocation -> running.get());
        doAnswer(invocation -> {
            running.set(false);
            return null;
        }).when(handle).stop();
        return handle;
    }
}
