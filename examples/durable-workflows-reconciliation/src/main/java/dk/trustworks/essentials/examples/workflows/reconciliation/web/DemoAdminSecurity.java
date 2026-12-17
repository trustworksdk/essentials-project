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

import dk.trustworks.essentials.shared.security.*;
import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

import java.util.Optional;

/**
 * A demo security setup for the Essentials admin console ({@code /essentials/admin}) and its API: every request is
 * the one local user {@value #DEMO_PRINCIPAL}, who holds every role ({@code essentials_admin}, the workflow reader,
 * writer and payload reader roles, and every other admin role).
 * <p>
 * <b>This is for running the example on a laptop, never for production.</b> It authenticates nobody: anyone who can
 * reach the port can cancel, terminate, signal or upgrade workflows, purge queues and release locks. It is active only
 * when {@value #ENABLED_PROPERTY}{@code =true} (default {@code false}) and logs a warning at startup when it is.
 * Without the property the starters' no-access defaults stay in place: the console page loads, but shows no view and
 * every admin API call is refused (401). A real application supplies its own {@link EssentialsAuthenticatedUser} and
 * {@link EssentialsSecurityProvider} beans, backed by its own authentication.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = DemoAdminSecurity.ENABLED_PROPERTY, havingValue = "true")
public class DemoAdminSecurity {
    public static final String ENABLED_PROPERTY = "reconciliation.demo-admin.enabled";
    public static final String DEMO_PRINCIPAL   = "local-demo-admin";

    private static final Logger log = LoggerFactory.getLogger(DemoAdminSecurity.class);

    public DemoAdminSecurity() {
        log.warn("{}=true: every request to the Essentials admin console and API is treated as '{}' holding ALL roles, " +
                 "with no authentication. For running the example on a laptop only; never enable it anywhere else",
                 ENABLED_PROPERTY, DEMO_PRINCIPAL);
    }

    @Bean
    EssentialsAuthenticatedUser demoAdminUser() {
        return new DemoAdminUser();
    }

    @Bean
    EssentialsSecurityProvider demoAdminSecurityProvider() {
        return new DemoAdminSecurityProvider();
    }

    /** The one local user, holding every role */
    static final class DemoAdminUser implements EssentialsAuthenticatedUser {
        @Override
        public Object getPrincipal() {
            return DEMO_PRINCIPAL;
        }

        @Override
        public boolean isAuthenticated() {
            return true;
        }

        @Override
        public boolean hasRole(String role) {
            return true;
        }

        @Override
        public Optional<String> getPrincipalName() {
            return Optional.of(DEMO_PRINCIPAL);
        }

        @Override
        public boolean hasAdminRole() {
            return true;
        }

        @Override
        public boolean hasLockReaderRole() {
            return true;
        }

        @Override
        public boolean hasLockWriterRole() {
            return true;
        }

        @Override
        public boolean hasQueueReaderRole() {
            return true;
        }

        @Override
        public boolean hasQueuePayloadReaderRole() {
            return true;
        }

        @Override
        public boolean hasQueueWriterRole() {
            return true;
        }

        @Override
        public boolean hasSubscriptionReaderRole() {
            return true;
        }

        @Override
        public boolean hasSubscriptionWriterRole() {
            return true;
        }

        @Override
        public boolean hasSchedulerReaderRole() {
            return true;
        }

        @Override
        public boolean hasSchedulerWriterRole() {
            return true;
        }

        @Override
        public boolean hasPostgresqlStatsReaderRole() {
            return true;
        }

        @Override
        public void logout() {
        }
    }

    /** Allows every role to the demo user, and nothing to any other principal */
    static final class DemoAdminSecurityProvider implements EssentialsSecurityProvider {
        @Override
        public boolean isAllowed(Object principal, String requiredRole) {
            return DEMO_PRINCIPAL.equals(principal);
        }

        @Override
        public Optional<String> getPrincipalName(Object principal) {
            return Optional.ofNullable(principal).map(Object::toString);
        }
    }
}
