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

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>Test-only</b> seams of a processor: its mutants and how it subscribes (a test routes it through the engine's
 * package-private seams). Package-private; {@link #NONE} in normal use.
 */
record ProcessorSeams(Set<ProcessorMutant> mutants, Subscriber subscriber) {
    static final ProcessorSeams NONE = new ProcessorSeams(Set.of(), Subscriber.PUBLIC);

    ProcessorSeams {
        mutants = mutants.isEmpty() ? Set.of() : EnumSet.copyOf(mutants);
    }

    boolean has(ProcessorMutant mutant) {
        return mutants.contains(mutant);
    }

    /**
     * Runs {@code work} on a new virtual thread named {@code threadName} and waits for it, rethrowing what it threw. A
     * mutant uses it to step out of the caller's thread-bound unit of work, so its own unit of work is a separate transaction.
     */
    static void runOnOwnThread(String threadName, Runnable work) {
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofVirtual().name(threadName).start(() -> {
            try {
                work.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for " + threadName, e);
        }
        switch (failure.get()) {
            case null -> { }
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            case Throwable e -> throw new IllegalStateException(threadName + " failed", e);
        }
    }

    /** How a processor subscribes */
    @FunctionalInterface
    interface Subscriber {
        Subscriber PUBLIC = (eventLog, definition, handler, source) -> switch (handler) {
            case PeriodicHandler periodic -> eventLog.subscribe(definition, periodic);
            case PageHandler page -> eventLog.subscribe(definition, page, source);
        };

        /** @param source the page source of a {@link PageHandler}; ignored for a {@link PeriodicHandler} */
        SubscriptionHandle subscribe(EventLog eventLog, SubscriptionDefinition definition, DeliveryHandler handler, PageTransactionSource source) throws SQLException;
    }
}
