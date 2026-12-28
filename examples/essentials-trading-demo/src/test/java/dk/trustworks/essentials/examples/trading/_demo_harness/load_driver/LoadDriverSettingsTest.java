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

package dk.trustworks.essentials.examples.trading._demo_harness.load_driver;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * The driver logs its settings and writes them to its report, a file people pass around: the operator's password must be
 * in neither.
 */
class LoadDriverSettingsTest {
    private static final String PASSWORD = "not-for-the-report";

    @Test
    void the_logged_settings_leave_out_the_operator_password_only() {
        var settings = LoadDriverSettings.fromArguments(new String[]{"--operator-password=" + PASSWORD, "--population=321"});

        assertThat(settings.toString()).doesNotContain(PASSWORD)
                                       .contains("operatorUser=operator@demo.local", "population=321", "session=09:30-16:00");
    }

    @Test
    void the_reported_settings_leave_out_the_operator_password_only() {
        var settings = LoadDriverSettings.fromArguments(new String[]{"--operator-password=" + PASSWORD, "--population=321"});

        var report = new BrokerageHttp(new StepStats(), "operator", "unused").write(Map.of("settings", settings));

        assertThat(report).doesNotContain(PASSWORD)
                          .contains("\"operatorUser\":\"operator@demo.local\"", "\"population\":321", "\"session\":\"09:30-16:00\"");
    }

    @Test
    void the_operator_password_comes_from_the_argument_then_the_environment_then_the_demo() {
        var environment = Map.of("LOAD_DRIVER_OPERATOR_PASSWORD", "from-the-environment");

        assertThat(LoadDriverSettings.fromArguments(new String[]{"--operator-password=" + PASSWORD}, environment).operatorPassword().value()).isEqualTo(PASSWORD);
        assertThat(LoadDriverSettings.fromArguments(new String[0], environment).operatorPassword().value()).isEqualTo("from-the-environment");
        assertThat(LoadDriverSettings.fromArguments(new String[0], Map.of()).operatorPassword().value()).isEqualTo("operator-demo-password");
    }

    @Test
    void a_malformed_argument_is_named_by_its_position_not_its_text() {
        assertThatThrownBy(() -> LoadDriverSettings.fromArguments(new String[]{"--operator-password=", PASSWORD}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("argument 2")
                .hasMessageNotContaining(PASSWORD);
    }
}
