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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.*;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationMessages.Outcome;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The page's wiring, with {@link ReconciliationImports} mocked: no database, no engine. The nested configuration keeps
 * {@code @WebMvcTest} from picking up {@code ReconciliationApplication}, whose beans need the event log.
 */
@WebMvcTest(ReconciliationController.class)
class ReconciliationControllerTest {
    @SpringBootConfiguration
    @Import(ReconciliationController.class)
    static class PageOnly {
    }

    static final WorkflowId WAITING   = WorkflowId.of("recon-aaaa");
    static final WorkflowId COMPLETED = WorkflowId.of("recon-bbbb");
    static final WorkflowId RUNNING   = WorkflowId.of("recon-cccc");

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReconciliationImports imports;

    @Test
    void the_page_lists_the_imports_and_offers_a_decision_only_for_one_waiting_for_approval() throws Exception {
        when(imports.recentImports(anyInt())).thenReturn(List.of(summary(WAITING, WorkflowInstanceStatus.WAITING_TIMER, null),
                                                                 summary(RUNNING, WorkflowInstanceStatus.RUNNING, "preview#3"),
                                                                 summary(COMPLETED, WorkflowInstanceStatus.COMPLETED, null)));
        when(imports.hasAccountFor("DEMO-0")).thenReturn(false);

        mvc.perform(get("/reconciliation"))
           .andExpect(status().isOk())
           .andExpect(view().name("reconciliation/index"))
           .andExpect(content().string(containsString("Open demo accounts")))
           .andExpect(content().string(containsString("WAITING_TIMER")))
           .andExpect(content().string(containsString("preview#3")))
           .andExpect(content().string(containsString("COMPLETED")))
           .andExpect(content().string(containsString("/reconciliation/imports/recon-aaaa/approve")))
           .andExpect(content().string(containsString("/reconciliation/imports/recon-aaaa/reject")))
           .andExpect(content().string(not(containsString("/reconciliation/imports/recon-bbbb/approve"))))
           .andExpect(content().string(not(containsString("/reconciliation/imports/recon-cccc/approve"))));
    }

    @Test
    void values_from_the_database_are_escaped() throws Exception {
        var status = new WorkflowStatus(WorkflowType.of("ReconciliationImport", 1), COMPLETED, 0, WorkflowInstanceStatus.COMPLETED,
                                        null, 0, null, null, Instant.EPOCH, Instant.EPOCH, null);
        when(imports.status(COMPLETED)).thenReturn(Optional.of(status));
        when(imports.reportIds(COMPLETED)).thenReturn(List.of("r1"));
        when(imports.report("r1")).thenReturn(Optional.of(new Report("r1", COMPLETED.toString(), Outcome.REJECTED, 0, "", "<script>x</script>")));

        mvc.perform(get("/reconciliation/imports/recon-bbbb"))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("&lt;script&gt;x&lt;/script&gt;")))
           .andExpect(content().string(not(containsString("<script>x</script>"))));
    }

    @Test
    void the_imports_fragment_is_only_the_table() throws Exception {
        when(imports.recentImports(anyInt())).thenReturn(List.of(summary(COMPLETED, WorkflowInstanceStatus.COMPLETED, null)));

        mvc.perform(get("/reconciliation/imports"))
           .andExpect(status().isOk())
           .andExpect(content().string(containsString("id=\"imports\"")))
           .andExpect(content().string(not(containsString("<h1>"))));
    }

    @Test
    void approve_and_reject_signal_the_import() throws Exception {
        mvc.perform(post("/reconciliation/imports/recon-aaaa/approve").param("by", "alice"))
           .andExpect(status().is3xxRedirection())
           .andExpect(redirectedUrl("/reconciliation"))
           .andExpect(flash().attribute("message", "Approved recon-aaaa"));
        verify(imports).approve(WAITING, "alice");

        mvc.perform(post("/reconciliation/imports/recon-aaaa/reject").param("by", "bob").param("reason", "too many breaks"))
           .andExpect(status().is3xxRedirection());
        verify(imports).reject(WAITING, "bob", "too many breaks");
    }

    @Test
    void the_report_page_shows_outcome_and_chunks() throws Exception {
        when(imports.status(COMPLETED)).thenReturn(Optional.empty());
        when(imports.reportIds(COMPLETED)).thenReturn(List.of("r1"));
        when(imports.report("r1")).thenReturn(Optional.of(new Report("r1", COMPLETED.toString(), Outcome.PARTIALLY_APPLIED, 3, "[3, 4]", "drift")));

        mvc.perform(get("/reconciliation/imports/recon-bbbb"))
           .andExpect(status().isOk())
           .andExpect(view().name("reconciliation/import"))
           .andExpect(content().string(containsString("PARTIALLY_APPLIED")))
           .andExpect(content().string(containsString("[3, 4]")))
           .andExpect(content().string(containsString("drift")));
    }

    @Test
    void open_demo_accounts_opens_them_once() throws Exception {
        when(imports.hasAccountFor("DEMO-0")).thenReturn(false);
        mvc.perform(post("/reconciliation/demo-accounts")).andExpect(status().is3xxRedirection());
        verify(imports).openAccounts(argThat(openings -> openings.size() == ReconciliationController.DEMO_ACCOUNTS
                && openings.getFirst().externalRef().equals("DEMO-0")));

        clearInvocations(imports);
        when(imports.hasAccountFor("DEMO-0")).thenReturn(true);
        mvc.perform(post("/reconciliation/demo-accounts")).andExpect(status().is3xxRedirection());
        verify(imports, never()).openAccounts(any());
    }

    @Test
    void generate_imports_a_file_only_once_the_demo_accounts_are_open() throws Exception {
        when(imports.hasAccountFor("DEMO-0")).thenReturn(false);
        mvc.perform(post("/reconciliation/generate").param("lineCount", "100"))
           .andExpect(flash().attribute("error", "Open the demo accounts first"));
        verify(imports, never()).importFile(any());

        when(imports.hasAccountFor("DEMO-0")).thenReturn(true);
        when(imports.importFile(any())).thenReturn(WAITING);
        mvc.perform(post("/reconciliation/generate").param("lineCount", "100").param("failChecks", "true"))
           .andExpect(status().is3xxRedirection())
           .andExpect(flash().attribute("message", containsString("recon-aaaa")));
        verify(imports).importFile(argThat(bytes -> new String(bytes, StandardCharsets.UTF_8).contains("DEMO-")));
    }

    @Test
    void an_uploaded_file_is_passed_to_import_file_and_a_refused_one_is_reported() throws Exception {
        var content = "any bytes".getBytes(StandardCharsets.UTF_8);
        when(imports.importFile(content)).thenReturn(WAITING);
        mvc.perform(multipart("/reconciliation/upload").file(new MockMultipartFile("file", "recon.txt", "text/plain", content)))
           .andExpect(flash().attribute("message", containsString("recon-aaaa")));
        verify(imports).importFile(content);

        when(imports.importFile(any())).thenThrow(new IllegalArgumentException("no trailer"));
        mvc.perform(multipart("/reconciliation/upload").file(new MockMultipartFile("file", "bad.txt", "text/plain", new byte[]{1})))
           .andExpect(flash().attribute("error", containsString("no trailer")));
    }

    /** {@code step} is the open step, null when none is open */
    private static ImportSummary summary(WorkflowId id, WorkflowInstanceStatus instanceStatus, String step) {
        var status = new WorkflowStatus(WorkflowType.of("ReconciliationImport", 1), id, 0, instanceStatus, step == null ? null : StepId.of(step), 1, null, null,
                                        Instant.EPOCH, Instant.EPOCH, null);
        return new ImportSummary(id, 1234, Instant.EPOCH, status);
    }
}
