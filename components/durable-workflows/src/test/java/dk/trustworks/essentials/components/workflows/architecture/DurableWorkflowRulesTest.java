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

package dk.trustworks.essentials.components.workflows.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import dk.trustworks.essentials.components.foundation.test.architecture.DurableWorkflowRules;
import dk.trustworks.essentials.components.workflows.architecture.bad.ClockReadingWorkflow;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enforcement layer 2: {@link DurableWorkflowRules} against the verification examples (clean) and a deliberately bad
 * definition.
 */
class DurableWorkflowRulesTest {
    @Test
    void the_examples_access_nothing_banned() {
        var classes = new ClassFileImporter().importPackages("dk.trustworks.essentials.components.workflows.examples");

        DurableWorkflowRules.definitionsAreDeterministic().check(classes);
    }

    @Test
    void a_clock_call_a_random_uuid_and_a_clock_in_a_lambda_are_caught() {
        var classes = new ClassFileImporter().importPackagesOf(ClockReadingWorkflow.class);

        var result = DurableWorkflowRules.definitionsAreDeterministic().evaluate(classes);

        assertThat(result.hasViolation()).isTrue();
        var report = String.join("\n", result.getFailureReport().getDetails());
        assertThat(report).contains("Instant.now()").contains("UUID.randomUUID()").contains("LocalDate.now(")
                          .contains("Clock.systemUTC()").contains("reads the clock");
    }

    @Test
    void the_engine_s_own_step_workflow_is_clean() {
        var classes = new ClassFileImporter().importPackages("dk.trustworks.essentials.components.workflows.dsl");

        DurableWorkflowRules.definitionsAreDeterministic().check(classes);
    }
}
