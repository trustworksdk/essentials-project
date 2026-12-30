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

package dk.trustworks.essentials.components.workflows.upgrade;

/**
 * An upgrade (or the resume of a diverged instance) was refused; nothing was appended and the instance stays on its
 * version. {@link #retryLater()} tells the two kinds apart:
 * <ul>
 *     <li>{@code true}: the instance is not at a safe point, an activity attempt is claimed and not yet finished. Retry
 *     the upgrade once it has finished.</li>
 *     <li>{@code false}: the instance cannot take this upgrade as it is: it has stopped, runs another version, or the
 *     replay of its mapped history through the new version diverged. Retrying will not help without a new upgrade or
 *     version.</li>
 * </ul>
 * An {@link IllegalStateException}, so a caller that does not care about the kind can treat it as one.
 */
public final class WorkflowUpgradeRefusedException extends IllegalStateException {
    private final boolean retryLater;

    public WorkflowUpgradeRefusedException(String message, boolean retryLater) {
        super(message);
        this.retryLater = retryLater;
    }

    /** @return true when the refusal is temporary: an attempt is running, retry later */
    public boolean retryLater() {
        return retryLater;
    }
}
