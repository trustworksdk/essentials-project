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

package dk.trustworks.essentials.components.workflows.engine;

import dk.trustworks.essentials.components.workflows.WorkflowName;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Which workflow types the {@link TransitionLoop} runs the double run for (enforcement layer 3): {@code decide} twice
 * per transition on two independently folded states, failing the transition with
 * {@link NonDeterministicWorkflowException} when the effect lists differ. It catches non-determinism wherever it hides
 * (a helper, a library, the iteration order of a hash-based collection), as long as a test or shadow run exercises
 * that path, at the cost of a second fold and {@code decide} per transition.
 * <p>
 * Tests and shadow runs use {@link #always()}; production defaults to {@link #off()} and opts in per workflow type
 * with {@link #forTypes(WorkflowName...)}. The Spring Boot starter (phase 10) maps
 * {@code essentials.workflows.verify-determinism} onto this setting.
 */
public final class DeterminismVerification {
    private static final DeterminismVerification OFF    = new DeterminismVerification(false, Set.of());
    private static final DeterminismVerification ALWAYS = new DeterminismVerification(true, Set.of());

    private final boolean           all;
    private final Set<WorkflowName> types;

    private DeterminismVerification(boolean all, Set<WorkflowName> types) {
        this.all = all;
        this.types = Set.copyOf(types);
    }

    /**
     * No double run: the production default.
     */
    public static DeterminismVerification off() {
        return OFF;
    }

    /**
     * A double run on every transition of every type: test mode and shadow runs.
     */
    public static DeterminismVerification always() {
        return ALWAYS;
    }

    /**
     * A double run for the given types only: the production opt-in.
     */
    public static DeterminismVerification forTypes(WorkflowName... types) {
        requireNonNull(types, "No types provided");
        return new DeterminismVerification(false, new HashSet<>(Arrays.asList(types)));
    }

    /**
     * @return this setting with {@code type} added
     */
    public DeterminismVerification and(WorkflowName type) {
        requireNonNull(type, "No type provided");
        if (all) {
            return this;
        }
        var next = new HashSet<>(types);
        next.add(type);
        return new DeterminismVerification(false, next);
    }

    public boolean appliesTo(WorkflowName type) {
        return all || types.contains(type);
    }

    @Override
    public String toString() {
        return all ? "DeterminismVerification[always]" : "DeterminismVerification" + types;
    }
}
