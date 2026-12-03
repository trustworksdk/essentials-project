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

package dk.trustworks.essentials.components.queue.shardowned;

import com.zaxxer.hikari.*;
import org.junit.jupiter.api.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The listener's connection comes from the application's pool and goes back to it when the listener stops. LISTEN is
 * per-connection state that a pool does not reset, so a connection returned still listening would keep queueing
 * {@link ShardWakeupListener#CHANNEL} notifications for whichever borrower got it next - a connection that never reads
 * them, so the backend's notification queue grows until PostgreSQL warns and, at its limit, refuses NOTIFY.
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardWakeupListenerUnlistenIT {
    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource pool;

    @BeforeEach
    void setUp() {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        // One physical connection: the listener's is the one the next borrower gets
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);
        pool = new HikariDataSource(config);
    }

    @AfterEach
    void tearDown() {
        pool.close();
    }

    @Test
    void the_connection_goes_back_to_the_pool_no_longer_listening() throws Exception {
        var backendBefore = backendPid();

        var listener = new ShardWakeupListener(pool, Map.of("1:u:0", new ShardWakeup()));
        listener.start();
        try {
            var deadline = System.nanoTime() + 10_000_000_000L;
            while (listener.reconnects() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(listener.reconnects()).as("LISTEN was established").isPositive();
        } finally {
            listener.stop();
        }

        // Blocks until the listener's loop has seen the stop and handed its connection back
        try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
            assertThat(backendPid(statement)).as("the same physical connection the listener used").isEqualTo(backendBefore);
            var channels = new ArrayList<String>();
            try (var rs = statement.executeQuery("SELECT pg_listening_channels()")) {
                while (rs.next()) {
                    channels.add(rs.getString(1));
                }
            }
            assertThat(channels).as("channels the returned connection still listens on").isEmpty();
        }
    }

    private int backendPid() throws SQLException {
        try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
            return backendPid(statement);
        }
    }

    private static int backendPid(Statement statement) throws SQLException {
        try (var rs = statement.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
