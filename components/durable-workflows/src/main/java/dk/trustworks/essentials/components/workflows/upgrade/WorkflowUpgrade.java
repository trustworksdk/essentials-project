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

import dk.trustworks.essentials.components.workflows.WorkflowType;

/**
 * Moves a running instance from one version to a newer one. Started by an operator, never automatically; refused
 * when the newer version would diverge from the mapped history.
 * <p>
 * Besides renaming and dropping step ids ({@link #stepIds()}), an upgrade may convert the values the history holds into
 * the newer version's types ({@link #payloads()}). After the upgrade has been checked, the newer version receives
 * {@code Fact.Upgraded}, where it can schedule a step that fetches data the older version never held.
 */
public interface WorkflowUpgrade {
    WorkflowType from();

    WorkflowType to();

    StepIdMap stepIds();

    /**
     * How the history's values are converted into the newer version's types (design *Versioning* point 3b). Run once,
     * inside the upgrade transition, on the history read through {@link #stepIds()}; the values it changes are
     * recorded in {@code WorkflowUpgraded}.
     *
     * @return {@link PayloadConversion#none()} by default
     */
    default PayloadConversion payloads() {
        return PayloadConversion.none();
    }
}
