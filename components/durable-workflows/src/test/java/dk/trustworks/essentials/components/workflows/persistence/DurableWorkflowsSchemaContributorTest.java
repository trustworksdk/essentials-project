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

package dk.trustworks.essentials.components.workflows.persistence;

import dk.trustworks.essentials.components.foundation.test.schema.SchemaReapplyLockProbe;
import org.junit.jupiter.api.Test;

class DurableWorkflowsSchemaContributorTest {
    /**
     * The repeatable changes run on every start. One that takes a table lock even when its object exists (a bare
     * {@code CREATE INDEX IF NOT EXISTS}) makes a starting instance wait for, then block, the writes of the instances
     * already running.
     */
    @Test
    void no_repeatable_statement_locks_its_table_when_already_applied() {
        SchemaReapplyLockProbe.assertNoRepeatableStatementLocksItsTable(new DurableWorkflowsSchemaContributor());
    }
}
