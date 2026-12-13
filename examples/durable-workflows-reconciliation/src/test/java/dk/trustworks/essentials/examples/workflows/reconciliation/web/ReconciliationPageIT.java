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

package dk.trustworks.essentials.examples.workflows.reconciliation.web;

import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.ImportSummary;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFileGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The page against the real application context and database: open the demo accounts, upload a file, generate files
 * whose checks fail, and approve one and reject the other at step 6. Its own class (and container), because
 * {@code ReconciliationApplicationIT} asserts table-wide counts that the demo accounts would change. Runs with
 * {@link DemoAdminSecurity} on, so it also shows the Essentials admin console with its Workflows view, and the
 * workflows admin API listing the imports; {@code ReconciliationAdminConsoleSecuredIT} covers the default (off).
 */
@Testcontainers
@SpringBootTest(classes = ReconciliationApplication.class)
@AutoConfigureMockMvc
// Close the context while the container still runs (see ReconciliationApplicationIT)
@DirtiesContext
class ReconciliationPageIT {
    @Container
    static final PostgreSQLContainer postgres = EssentialsTestContainers.postgres();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        registry.add("RECONCILIATION_DB_URL", postgres::getJdbcUrl);
        registry.add("RECONCILIATION_DB_USER", postgres::getUsername);
        registry.add("RECONCILIATION_DB_PASSWORD", postgres::getPassword);
        registry.add("RECONCILIATION_ACTIVITY_TOKEN_KEY", () -> Base64.getEncoder().encodeToString(key));
        registry.add(DemoAdminSecurity.ENABLED_PROPERTY, () -> "true");
    }

    @Autowired
    MockMvc               mvc;
    @Autowired
    ReconciliationImports imports;

    @Test
    void a_person_imports_files_and_approves_or_rejects_them_through_the_page() throws Exception {
        mvc.perform(get("/reconciliation"))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("Open demo accounts")))
           .andExpect(content().string(containsString("href=\"/essentials/admin\"")));

        mvc.perform(post("/reconciliation/demo-accounts")).andExpect(status().is3xxRedirection());
        mvc.perform(post("/reconciliation/demo-accounts")).andExpect(flash().attribute("message", "The demo accounts are already open"));

        // An uploaded file with every line matched is applied without a decision
        var clean = new ReconciliationFileGenerator(1).generate(300, ReconciliationController.demoExternalRefs(), 0.0);
        mvc.perform(multipart("/reconciliation/upload").file(new MockMultipartFile("file", "clean.txt", "text/plain", clean)))
           .andExpect(status().is3xxRedirection());
        var uploaded = imports.importFile(clean); // the same bytes: the id of the import the upload started
        assertThat(imports.recentImports(10)).extracting(ImportSummary::workflowId).containsExactly(uploaded);
        awaitStatus(uploaded, WorkflowInstanceStatus.COMPLETED);

        // Two generated files whose checks fail wait at step 6
        mvc.perform(post("/reconciliation/generate").param("lineCount", "600").param("failChecks", "true")).andExpect(status().is3xxRedirection());
        mvc.perform(post("/reconciliation/generate").param("lineCount", "600").param("failChecks", "true")).andExpect(status().is3xxRedirection());
        var waiting = await().atMost(Duration.ofSeconds(60))
                             .pollInterval(Duration.ofMillis(200))
                             .until(() -> imports.recentImports(10).stream().filter(ImportSummary::waitingForApproval).map(ImportSummary::workflowId).toList(),
                                    ids -> ids.size() == 2);
        var toApprove = waiting.get(0);
        var toReject  = waiting.get(1);

        mvc.perform(get("/reconciliation"))
           .andExpect(content().string(containsString("/reconciliation/imports/" + toApprove + "/approve")));

        mvc.perform(post("/reconciliation/imports/{id}/approve", toApprove.toString()).param("by", "alice")).andExpect(status().is3xxRedirection());
        mvc.perform(post("/reconciliation/imports/{id}/reject", toReject.toString()).param("by", "bob").param("reason", "too many breaks"))
           .andExpect(status().is3xxRedirection());
        awaitStatus(toApprove, WorkflowInstanceStatus.COMPLETED);
        awaitStatus(toReject, WorkflowInstanceStatus.COMPLETED);

        mvc.perform(get("/reconciliation/imports/{id}", toApprove.toString())).andExpect(content().string(containsString("APPLIED")));
        mvc.perform(get("/reconciliation/imports/{id}", toReject.toString())).andExpect(content().string(containsString("REJECTED")));
        mvc.perform(get("/reconciliation/imports/{id}", uploaded.toString())).andExpect(content().string(containsString("APPLIED")));
        assertThat(imports.recentImports(10)).hasSize(3).noneMatch(ImportSummary::waitingForApproval);

        // The Essentials admin console, as the demo user holding every role: the Workflows view is contributed
        mvc.perform(get("/essentials/admin"))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString(DemoAdminSecurity.DEMO_PRINCIPAL)))
           .andExpect(content().string(containsString(">Workflows<")))
           .andExpect(content().string(containsString("/essentials-admin/contrib/workflows/workflows.js")));
        // ... and the workflows admin API lists the three imports
        mvc.perform(get("/api/essentials/admin/v1/workflows/instances").param("type", "ReconciliationImport"))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString(uploaded.toString())))
           .andExpect(content().string(containsString(toApprove.toString())))
           .andExpect(content().string(containsString(toReject.toString())));
    }

    private void awaitStatus(WorkflowId id, WorkflowInstanceStatus expected) {
        await().atMost(Duration.ofSeconds(60))
               .pollInterval(Duration.ofMillis(200))
               .until(() -> imports.status(id).map(WorkflowStatus::status).orElse(null), s -> s == expected);
    }
}
