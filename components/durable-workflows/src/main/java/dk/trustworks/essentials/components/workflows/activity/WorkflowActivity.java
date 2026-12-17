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

package dk.trustworks.essentials.components.workflows.activity;

import java.lang.annotation.*;

/**
 * Registers an {@link Activity} or {@link AsyncActivity} under a stable activity type name, which the history records
 * instead of a class name.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Documented
public @interface WorkflowActivity {
    /**
     * The activity type, e.g. {@code Inventory.Reserve}. Stable: renaming it breaks running instances.
     */
    String value();

    /**
     * Run inside the transition's transaction, exactly once together with the workflow's progress. Such an activity
     * may only write through the current unit of work and must not call out.
     */
    boolean transactional() default false;

    /**
     * Only with {@link #transactional()}: run in a unit of work that is always rolled back (a domain dry-run).
     * Event-log appends are refused inside it.
     */
    boolean rollbackOnly() default false;

    /**
     * The most attempts of this activity type running at once on one application instance.
     */
    int maxConcurrent() default 16;
}
