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

import dk.trustworks.essentials.components.eventlog.EventLog;
import dk.trustworks.essentials.components.foundation.transaction.UnitOfWork;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.*;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/**
 * spring-tx is {@code provided}: an application on foundation's JDBI unit of work has no Spring on its class path.
 * {@link EventLogEventStore} calls {@link EventLogCommits#afterCommit(UnitOfWork, EventLog, String)} on every append,
 * so loading, linking and running that path must never need an {@code org.springframework} class.
 */
class EventLogCommitsWithoutSpringTest {
    private static final String PROCESSOR_PACKAGE = EventLogCommits.class.getPackageName() + ".";

    @Test
    void afterCommit_on_a_unit_of_work_runs_without_spring_on_the_class_path() throws Exception {
        var eventLog       = EventLog.builder().setDataSource(new PGSimpleDataSource()).build();
        var commitCallback = eventLog.commitCallback();
        var unitOfWork     = mock(UnitOfWork.class);
        when(unitOfWork.getUnitOfWorkLifecycleCallbackResources(commitCallback)).thenReturn(List.of());

        try (var noSpring = new NoSpringClassLoader(getClass().getClassLoader())) {
            // initialize = true links the class, which runs the bytecode verifier over every method
            var commits = Class.forName(EventLogCommits.class.getName(), true, noSpring);
            assertThat(commits.getClassLoader()).isSameAs(noSpring);
            commits.getMethod("afterCommit", UnitOfWork.class, EventLog.class, String.class)
                   .invoke(null, unitOfWork, eventLog, "Orders");
        }

        verify(unitOfWork).registerLifecycleCallbackForResource("Orders", commitCallback);
    }

    /**
     * Defines the processor package's classes itself (so their Spring references resolve here) and refuses every
     * {@code org.springframework} class; everything else comes from the parent.
     */
    private static final class NoSpringClassLoader extends ClassLoader implements Closeable {
        NoSpringClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("org.springframework.")) {
                throw new ClassNotFoundException(name + " (no Spring on the class path)");
            }
            if (!name.startsWith(PROCESSOR_PACKAGE)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                var loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = define(name);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private Class<?> define(String name) throws ClassNotFoundException {
            try (var in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) {
                    throw new ClassNotFoundException(name);
                }
                var bytes = in.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }

        @Override
        public void close() {
        }
    }
}
