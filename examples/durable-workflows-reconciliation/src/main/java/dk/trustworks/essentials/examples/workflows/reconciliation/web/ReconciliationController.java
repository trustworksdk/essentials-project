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

import dk.trustworks.essentials.components.workflows.WorkflowId;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports;
import dk.trustworks.essentials.examples.workflows.reconciliation.ReconciliationImports.OpeningBalance;
import dk.trustworks.essentials.examples.workflows.reconciliation.file.ReconciliationFileGenerator;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.IntStream;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * A small page over {@link ReconciliationImports}: open demo accounts, generate or upload a file, watch the imports,
 * approve or reject one waiting at step 6 and read its report.
 * <p>
 * This is a teaching example: no action is authenticated and every POST is open to anyone who can reach the port,
 * including approving an import. A real application puts these behind authentication and takes the approver's name
 * from the signed-in user rather than from a form field.
 */
@Controller
@RequestMapping("/reconciliation")
public class ReconciliationController {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationController.class);

    static final int        DEMO_ACCOUNTS           = 20;
    static final BigDecimal DEMO_OPENING_CASH       = new BigDecimal("10000.00");
    static final int        MAX_GENERATED_LINES     = 100_000;
    /** A fifth of the lines reference no account; any file over 250 lines then has more than 50 breaks and needs approval */
    static final double     FAILING_UNMATCHED_RATIO = 0.2;
    static final int        LISTED_IMPORTS          = 50;

    private final ReconciliationImports imports;

    public ReconciliationController(ReconciliationImports imports) {
        this.imports = requireNonNull(imports, "No imports provided");
    }

    /** The counterparty refs the demo accounts are opened with, and the generated files reference */
    static List<String> demoExternalRefs() {
        return IntStream.range(0, DEMO_ACCOUNTS).mapToObj(i -> "DEMO-" + i).toList();
    }

    /**
     * Where the Essentials admin console is mounted, for the link in the page header (its Workflows view shows the
     * imports' workflow instances). Access to it is {@link DemoAdminSecurity}'s business.
     */
    @ModelAttribute("adminConsolePath")
    public String adminConsolePath(@Value("${essentials.admin-ui.base-path:/essentials/admin}") String basePath) {
        return basePath;
    }

    @GetMapping
    public String index(Model model) {
        model.addAttribute("imports", imports.recentImports(LISTED_IMPORTS));
        model.addAttribute("demoAccountsOpen", imports.hasAccountFor(demoExternalRefs().getFirst()));
        model.addAttribute("maxLines", MAX_GENERATED_LINES);
        return "reconciliation/index";
    }

    /** Only the imports table, which app.js fetches to refresh the statuses without reloading the page */
    @GetMapping("/imports")
    public String importsTable(Model model) {
        model.addAttribute("imports", imports.recentImports(LISTED_IMPORTS));
        return "reconciliation/index :: imports";
    }

    /** Opens the demo accounts once; a second click finds them open and does nothing */
    @PostMapping("/demo-accounts")
    public String openDemoAccounts(RedirectAttributes redirect) {
        var refs = demoExternalRefs();
        if (imports.hasAccountFor(refs.getFirst())) {
            return done(redirect, "The demo accounts are already open");
        }
        // openAccounts writes every account in one unit of work, so they are all open or none is
        imports.openAccounts(IntStream.range(0, refs.size())
                                      .mapToObj(i -> new OpeningBalance("demo-account-" + i, refs.get(i), DEMO_OPENING_CASH))
                                      .toList());
        return done(redirect, "Opened " + refs.size() + " demo accounts");
    }

    /** Generates a file against the demo accounts and imports it; {@code failChecks} makes step 6 wait for approval */
    @PostMapping("/generate")
    public String generate(@RequestParam int lineCount,
                           @RequestParam(defaultValue = "false") boolean failChecks,
                           RedirectAttributes redirect) {
        if (lineCount < 1 || lineCount > MAX_GENERATED_LINES) {
            return failed(redirect, "The line count must be between 1 and " + MAX_GENERATED_LINES);
        }
        if (!imports.hasAccountFor(demoExternalRefs().getFirst())) {
            return failed(redirect, "Open the demo accounts first");
        }
        // A new seed each time: the same bytes twice would be the same import
        var content = new ReconciliationFileGenerator(System.nanoTime())
                .generate(lineCount, demoExternalRefs(), failChecks ? FAILING_UNMATCHED_RATIO : 0.0);
        return started(redirect, imports.importFile(content));
    }

    @PostMapping("/upload")
    public String upload(@RequestParam("file") MultipartFile file, RedirectAttributes redirect) throws IOException {
        if (file.isEmpty()) {
            return failed(redirect, "Choose a file to upload");
        }
        try {
            return started(redirect, imports.importFile(file.getBytes()));
        } catch (RuntimeException e) {
            // Most likely a file without a valid trailer (MalformedReconciliationFileException)
            log.info("Upload of '{}' refused", file.getOriginalFilename(), e);
            return failed(redirect, "The file was not imported: " + e.getMessage());
        }
    }

    @PostMapping("/imports/{id}/approve")
    public String approve(@PathVariable String id, @RequestParam String by, RedirectAttributes redirect) {
        imports.approve(WorkflowId.of(id), by);
        return done(redirect, "Approved " + id);
    }

    @PostMapping("/imports/{id}/reject")
    public String reject(@PathVariable String id, @RequestParam String by, @RequestParam String reason, RedirectAttributes redirect) {
        imports.reject(WorkflowId.of(id), by, reason);
        return done(redirect, "Rejected " + id);
    }

    /** One import: its workflow status and its report, once the last step has written it */
    @GetMapping("/imports/{id}")
    public String importDetails(@PathVariable String id, Model model) {
        var workflowId = WorkflowId.of(id);
        model.addAttribute("workflowId", id);
        model.addAttribute("status", imports.status(workflowId).orElse(null));
        model.addAttribute("reports", imports.reportIds(workflowId).stream()
                                             .flatMap(reportId -> imports.report(reportId).stream())
                                             .toList());
        return "reconciliation/import";
    }

    private static String started(RedirectAttributes redirect, WorkflowId id) {
        return done(redirect, "Import " + id + " started (a file uploaded before is the same import)");
    }

    private static String done(RedirectAttributes redirect, String message) {
        redirect.addFlashAttribute("message", message);
        return "redirect:/reconciliation";
    }

    private static String failed(RedirectAttributes redirect, String message) {
        redirect.addFlashAttribute("error", message);
        return "redirect:/reconciliation";
    }
}
