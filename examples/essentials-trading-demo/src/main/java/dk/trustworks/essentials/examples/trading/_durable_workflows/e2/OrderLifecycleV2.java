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

package dk.trustworks.essentials.examples.trading._durable_workflows.e2;

/**
 * E2's {@link OrderLifecycle} version 2: the same lifecycle, with clearer names for the step that submits the order
 * ({@code submit} is now {@code submit-to-exchange}, after the request it sends) and for the timer at the business-day
 * close ({@code day-close} is now {@code business-day-close}). A running version 1 instance moves onto it through
 * {@link OrderLifecycleV1ToV2}, whose step id map carries both renames; without that map its history contradicts this
 * version as soon as the submit step was scheduled.
 * <p>
 * A copy of the durable-workflows module's E2 specification (its test sources, package
 * {@code dk.trustworks.essentials.components.workflows.examples.trading}), run here so the demo can show an upgrade. The
 * module must not depend on the demo, so the two are kept in step by hand: change the specification first.
 */
public class OrderLifecycleV2 extends OrderLifecycle {
    public static final String SUBMIT_STEP     = "submit-to-exchange";
    public static final String DAY_CLOSE_TIMER = "business-day-close";

    public OrderLifecycleV2() {
        super(2, SUBMIT_STEP, DAY_CLOSE_TIMER);
    }
}
