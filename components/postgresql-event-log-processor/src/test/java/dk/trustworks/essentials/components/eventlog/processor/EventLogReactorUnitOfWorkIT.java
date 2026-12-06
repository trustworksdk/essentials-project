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
import dk.trustworks.essentials.components.eventlog.processor.test_data.*;
import dk.trustworks.essentials.components.foundation.messaging.*;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.*;

/**
 * {@link EventLogReactor} honours {@code @MessageHandler(unitOfWork = …)} as the old engine's {@code EventProcessor} does,
 * given a {@code UnitOfWorkFactory} in its {@link EventLogProcessorDependencies}: a {@code REQUIRED} handler (the default)
 * writes in a unit of work of its own, committed when it returns and rolled back when it throws - and its
 * {@link ParkEventException} still reaches the engine unwrapped - while a {@code NONE} handler runs in none.
 * {@link EventLogViewProcessor} refuses a {@code NONE} handler at start: its handlers run in the page's transaction.
 */
class EventLogReactorUnitOfWorkIT extends AbstractProcessorIT {
    private static final long X = 37;

    /** Records each event in a table, through the unit of work the reactor opened for the call */
    static class Recorder extends EventLogReactor {
        final Set<Long>        withoutUnitOfWork = ConcurrentHashMap.newKeySet();
        private final AbstractProcessorIT test;
        long                   failAt = -1;

        Recorder(EventLogProcessorDependencies dependencies, AbstractProcessorIT test) {
            super("uow-recorder", List.of(ORDERS), dependencies);
            this.test = test;
        }

        @Override
        protected Optional<ErrorSettings> errorSettings() {
            return Optional.of(errors());
        }

        @MessageHandler
        void on(Added payload, DeliveredEvent event) {
            var unitOfWork = test.unitOfWorkFactory.getCurrentUnitOfWork();
            if (unitOfWork.isEmpty()) {
                withoutUnitOfWork.add(event.globalOrder().longValue());
                return;
            }
            unitOfWork.get().handle().execute("INSERT INTO reactor_effects (global_order) VALUES (?)", event.globalOrder().longValue());
            if (event.globalOrder().longValue() == failAt) {
                throw new ParkEventException("cannot record");
            }
        }
    }

    /** Calls an external system: must run without a unit of work */
    static class ExternalCaller extends EventLogReactor {
        final Set<Long>      calledWithoutUnitOfWork = ConcurrentHashMap.newKeySet();
        final Set<Long>      calledInUnitOfWork      = ConcurrentHashMap.newKeySet();
        private final AbstractProcessorIT test;

        ExternalCaller(EventLogProcessorDependencies dependencies, AbstractProcessorIT test) {
            super("uow-external-caller", List.of(ORDERS), dependencies);
            this.test = test;
        }

        @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
        void on(Added payload, DeliveredEvent event) {
            (test.unitOfWorkFactory.getCurrentUnitOfWork().isPresent() ? calledInUnitOfWork : calledWithoutUnitOfWork).add(event.globalOrder().longValue());
        }
    }

    /** A view handler cannot leave the page's transaction */
    static class NonTransactionalView extends EventLogViewProcessor {
        NonTransactionalView(EventLogProcessorDependencies dependencies) {
            super("uow-view", List.of(ORDERS), dependencies);
        }

        @MessageHandler(unitOfWork = UnitOfWorkMode.NONE)
        void on(Added payload) {
        }
    }

    @BeforeEach
    void createEffectsTable() {
        jdbi.useHandle(handle -> handle.execute("CREATE TABLE IF NOT EXISTS reactor_effects (global_order BIGINT PRIMARY KEY)"));
        jdbi.useHandle(handle -> handle.execute("TRUNCATE reactor_effects"));
    }

    private EventLogProcessorDependencies dependencies() {
        return new EventLogProcessorDependencies(eventLog, serializer, PageTransactionSource.engine()).withUnitOfWorkFactory(unitOfWorkFactory);
    }

    @Test
    void a_required_handler_writes_in_a_unit_of_work_of_its_own_and_a_failure_rolls_it_back_and_parks() throws Exception {
        appendEvents(-1);
        var recorder = new Recorder(dependencies(), this);
        recorder.failAt = X;
        recorder.start();
        try {
            var key = recorder.reactors().getFirst().key();
            awaitTrue("the events before it recorded", Duration.ofSeconds(20), () -> effects().containsAll(java.util.stream.LongStream.range(1, X).boxed().toList()));
            awaitTrue("the failing event parked", Duration.ofSeconds(20), () -> parked(key).stream().anyMatch(row -> row.globalOrder() == X));
            // ParkEventException reached the engine as thrown, not wrapped in the unit of work's UnitOfWorkException: parked at once
            assertThat(parked(key).stream().filter(row -> row.globalOrder() == X).findFirst().orElseThrow().attempts()).isEqualTo(1);
            // The failing call's insert was rolled back with its unit of work
            assertThat(effects()).doesNotContain(X);
            assertThat(recorder.withoutUnitOfWork).isEmpty();
        } finally {
            recorder.stop();
        }
    }

    @Test
    void a_none_handler_runs_without_a_unit_of_work() throws Exception {
        appendEvents(-1);
        var caller = new ExternalCaller(dependencies(), this);
        caller.start();
        try {
            awaitTrue("every event handled", Duration.ofSeconds(20), () -> caller.calledWithoutUnitOfWork.size() == EVENTS);
            assertThat(caller.calledInUnitOfWork).isEmpty();
        } finally {
            caller.stop();
        }
    }

    @Test
    void without_a_unit_of_work_factory_a_handler_runs_without_a_unit_of_work_as_before() throws Exception {
        appendEvents(-1);
        var recorder = new Recorder(new EventLogProcessorDependencies(eventLog, serializer, PageTransactionSource.engine()), this);
        recorder.start();
        try {
            awaitTrue("every event handled", Duration.ofSeconds(20), () -> recorder.withoutUnitOfWork.size() == EVENTS);
            assertThat(effects()).isEmpty();
        } finally {
            recorder.stop();
        }
    }

    @Test
    void a_view_processor_refuses_a_none_handler_at_start() {
        var view = new NonTransactionalView(new EventLogProcessorDependencies(eventLog, serializer, PageTransactionSource.engine()));

        assertThatThrownBy(view::start).isInstanceOf(IllegalStateException.class)
                                       .hasMessageContaining("UnitOfWorkMode.NONE")
                                       .hasMessageContaining("EventLogReactor");
        assertThat(view.isStarted()).isFalse();
    }

    private List<Long> effects() {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT global_order FROM reactor_effects").mapTo(Long.class).list());
    }
}
