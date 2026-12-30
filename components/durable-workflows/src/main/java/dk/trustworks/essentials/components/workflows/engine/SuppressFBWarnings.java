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

import java.lang.annotation.*;

/**
 * Suppresses the named SpotBugs patterns on one field. SpotBugs recognises the annotation by its simple name, so this
 * package-private copy needs no {@code spotbugs-annotations} dependency. On a record component it applies to the
 * component's field.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.FIELD)
@interface SuppressFBWarnings {
    /**
     * @return the SpotBugs bug patterns to suppress
     */
    String[] value();

    /**
     * @return why the report is not a defect here
     */
    String justification();
}
