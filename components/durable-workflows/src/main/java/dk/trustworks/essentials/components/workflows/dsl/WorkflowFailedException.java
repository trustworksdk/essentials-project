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

package dk.trustworks.essentials.components.workflows.dsl;

/**
 * Ends a {@link StepWorkflow#run} other than by returning: failing with compensation, or continuing as new.
 * Returned by {@link StepContext}, thrown by the author. One constructed directly fails the workflow and runs its
 * compensations, as {@link StepContext#failAndCompensate(String)} does.
 */
public final class WorkflowFailedException extends RuntimeException {
    private final boolean continueAsNew;
    private final Object  continueAsNewInput;

    public WorkflowFailedException(String message) {
        this(message, false, null);
    }

    private WorkflowFailedException(String message, boolean continueAsNew, Object continueAsNewInput) {
        super(message);
        this.continueAsNew = continueAsNew;
        this.continueAsNewInput = continueAsNewInput;
    }

    static WorkflowFailedException continuingAsNew(Object input) {
        return new WorkflowFailedException("continue as new", true, input);
    }

    boolean isContinueAsNew() {
        return continueAsNew;
    }

    Object continueAsNewInput() {
        return continueAsNewInput;
    }
}
