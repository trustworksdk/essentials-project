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

package dk.trustworks.essentials.components.workflows.shadow;

import dk.trustworks.essentials.components.workflows.WorkflowDefinition;

import java.time.Duration;
import java.util.function.Function;

/**
 * A dry-run of a definition: the same transition code against an in-memory history, with activities resolved by
 * stubs and time that is virtual. Nothing is appended, enqueued or committed, so it needs no database.
 */
public interface ShadowRun {
    /**
     * A shadow run of a definition instance, without a {@code DurableWorkflows}, for unit tests.
     */
    static ShadowRun of(WorkflowDefinition<?, ?> definition) {
        throw new UnsupportedOperationException("Built in phase 1");
    }

    ShadowRun input(Object input);

    /**
     * Resolves every step whose request is of {@code requestType}. A stub may throw to fail the attempt.
     */
    <REQ> ShadowRun stub(Class<REQ> requestType, Function<? super REQ, ?> result);

    /**
     * Delivers a signal when the virtual clock reaches {@code after} past the start.
     */
    ShadowRun signal(Duration after, Object signal);

    /**
     * An unstubbed activity fails the run. The default.
     */
    ShadowRun strict();

    /**
     * An unstubbed activity completes with a placeholder and is listed in {@link ShadowRunResult#unstubbed()}.
     */
    ShadowRun lenient();

    ShadowRunResult run();
}
