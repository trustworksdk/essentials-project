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
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.security.SecureRandom;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The application as it starts by default, without {@link DemoAdminSecurity}: the starters' no-access security is in
 * place, so the admin console page loads but offers no Workflows view, and the workflows admin API refuses the call.
 */
@Testcontainers
@SpringBootTest(classes = ReconciliationApplication.class)
@AutoConfigureMockMvc
// Close the context while the container still runs (see ReconciliationApplicationIT)
@DirtiesContext
class ReconciliationAdminConsoleSecuredIT {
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
    }

    @Autowired
    MockMvc mvc;

    @Test
    void without_the_demo_property_the_console_loads_but_the_workflows_api_refuses() throws Exception {
        mvc.perform(get("/essentials/admin"))
           .andExpect(status().isOk())
           .andExpect(content().string(not(containsString(">Workflows<"))))
           .andExpect(content().string(not(containsString(DemoAdminSecurity.DEMO_PRINCIPAL))));

        var status = mvc.perform(get("/api/essentials/admin/v1/workflows/instances").param("type", "ReconciliationImport"))
                        .andReturn().getResponse().getStatus();
        assertThat(status).isIn(401, 403);
        mvc.perform(post("/api/essentials/admin/v1/workflows/instances/{type}/{id}/terminate", "ReconciliationImport", "recon-unknown"))
           .andExpect(result -> assertThat(result.getResponse().getStatus()).isIn(401, 403));
    }
}
