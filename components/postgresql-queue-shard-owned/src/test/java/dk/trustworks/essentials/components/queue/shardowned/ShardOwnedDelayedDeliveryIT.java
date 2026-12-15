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
import dk.trustworks.essentials.components.queue.shardowned.spi.*;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Delayed delivery, on both lanes.
 * <p>
 * Two properties, and the second is the one that is easy to get wrong. A delayed message must not be
 * delivered early — that is the feature. It must also not be delivered *very* late, and nothing about
 * the normal read path makes that true: the row is invisible when the cursor passes it, so the reader
 * books it as a hole; the hole chase filters on visibility too and cannot resolve it; the hole is
 * abandoned after {@code holeExpiry}; and the head sweep it falls back on has backed off to
 * {@code maxSweepInterval} on a quiet shard. Left alone, a one-second delay arrives up to thirty
 * seconds late.
 */
@Testcontainers(disabledWithoutDocker = true)
class ShardOwnedDelayedDeliveryIT {

    private static final short QUEUE_ID    = 1;
    private static final int   SHARD_COUNT = 2;

    @Container
    static PostgreSQLContainer postgres = LabPostgres.create();

    private HikariDataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(30);
        dataSource = new HikariDataSource(config);
        ShardOwnedSchema.recreate(dataSource);
        ShardOwnedSchema.registerQueue(dataSource, QUEUE_ID, SHARD_COUNT);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void a_delayed_message_is_not_delivered_before_its_delay_and_not_long_after() throws Exception {
        var arrivals = new ConcurrentHashMap<String, Long>();
        try (var queue = new PostgresqlMessageQueue(dataSource, QUEUE_ID, SHARD_COUNT, "delay-1")) {
            queue.consume((messageId, key, payload, payloadType) -> arrivals.putIfAbsent(new String(payload, StandardCharsets.UTF_8),
                                                                 System.currentTimeMillis()),
                          ConsumerOptions.defaults());
            Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> queue.isStarted());

            var enqueuedAt = System.currentTimeMillis();
            queue.enqueue(List.of(Message.of("immediate".getBytes(StandardCharsets.UTF_8), 1),
                                  Message.delayed("late-2s".getBytes(StandardCharsets.UTF_8), 1, Duration.ofSeconds(2)),
                                  Message.delayedOrdered("late-ordered".getBytes(StandardCharsets.UTF_8), 1,
                                                         "k", 0L, Duration.ofSeconds(2))));

            Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> arrivals.containsKey("immediate"));
            assertThat(arrivals.get("immediate") - enqueuedAt)
                    .describedAs("an undelayed message in the same batch must not be held up by the delayed ones")
                    .isLessThan(2_000L);
            assertThat(arrivals)
                    .describedAs("nothing delayed may arrive while the immediate one has only just landed")
                    .doesNotContainKeys("late-2s", "late-ordered");

            // Generous upper bound, but far below the 30s maxSweepInterval a quiet shard backs off
            // to — which is what this would take without the owner parking on the due time.
            Awaitility.await().atMost(Duration.ofSeconds(12))
                      .until(() -> arrivals.containsKey("late-2s") && arrivals.containsKey("late-ordered"));

            for (var body : List.of("late-2s", "late-ordered")) {
                var waited = arrivals.get(body) - enqueuedAt;
                assertThat(waited).describedAs("%s must not arrive early", body).isGreaterThanOrEqualTo(1_900L);
                assertThat(waited).describedAs("%s must not arrive long after it was due", body).isLessThan(8_000L);
            }
        }
    }

    /**
     * A delayed row sits below the cursor as a hole until its delay passes, and the hole is written off
     * after {@code holeExpiry}. From then on nothing in memory protects it from the range delete that
     * acknowledges the messages after it, so with traffic flowing it used to be deleted undelivered.
     * {@code holeExpiry} is shortened so that happens well inside the delay.
     */
    @Test
    void a_delayed_message_survives_the_acknowledgement_of_the_traffic_after_it() throws Exception {
        var arrivals = ConcurrentHashMap.<String>newKeySet();
        try (var queue = new PostgresqlMessageQueue(dataSource, QUEUE_ID, SHARD_COUNT, "delay-3",
                                                    withHoleExpiry(Duration.ofMillis(200)))) {
            queue.consume((messageId, key, payload, payloadType) -> arrivals.add(new String(payload, StandardCharsets.UTF_8)),
                          ConsumerOptions.defaults());
            Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> queue.isStarted());

            queue.enqueue(Message.delayed("late".getBytes(StandardCharsets.UTF_8), 1, Duration.ofSeconds(2)));
            var sent = 0;
            var until = System.nanoTime() + Duration.ofMillis(1_500).toNanos();
            while (System.nanoTime() < until) {
                var batch = new ArrayList<Message>();
                for (var index = 0; index < 20; index++) {
                    batch.add(Message.of(("m-" + sent++).getBytes(StandardCharsets.UTF_8), 1));
                }
                queue.enqueue(batch);
                Thread.sleep(25L);
            }
            var expected = sent + 1;

            Awaitility.await().atMost(Duration.ofSeconds(15))
                      .untilAsserted(() -> assertThat(arrivals)
                              .as("the delayed message must be delivered, not deleted by a later message's ack")
                              .hasSize(expected)
                              .contains("late"));
        }
    }

    /**
     * The owner learns when its shard's next delayed row comes due from the head sweep, and the sweep backs off to
     * {@code maxSweepInterval} on a quiet shard. When the shard already held a delayed row due much later - a timer two
     * hours out - the last sweep left that later time as the wake-up, so a message enqueued afterwards with a short
     * delay was delivered by the next backed-off sweep instead of on time: its hole was written off after
     * {@code holeExpiry} (or never chased, past {@code maxHolesPerChase}), and on the ordered lane the watermark stepped
     * over it. Measured on a timer workload as a p99 lateness of 4-15 s for probes five seconds out.
     * <p>
     * The sweep interval is pinned at thirty seconds here, so a delivery that waits for the next sweep cannot pass.
     */
    @Test
    void a_delayed_message_is_delivered_on_time_when_its_shard_already_holds_a_later_delayed_row() throws Exception {
        var queueId = (short) 2;
        ShardOwnedSchema.registerQueue(dataSource, queueId, 1);
        var settings = ShardOwnerSettings.builder()
                                         .setHoleExpiry(Duration.ofMillis(200))
                                         .setSweepInterval(Duration.ofSeconds(30))
                                         .setMaxSweepInterval(Duration.ofSeconds(30))
                                         .build();
        // All three ordered keys on one unit, the far row's, so the delayed one is stepped over by the read that returns
        // the undelayed one, below a due time the sweep booked from the far row
        var keys = keysOnTheUnitOf("far", 2);
        var arrivals = new ConcurrentHashMap<String, Long>();
        try (var queue = new PostgresqlMessageQueue(dataSource, queueId, 1, "delay-4", settings)) {
            // Enqueued before anything consumes, so the takeover pass's head sweep finds them and books two hours out
            // as the shard's next due time on both lanes
            queue.enqueue(List.of(Message.delayed("far".getBytes(StandardCharsets.UTF_8), 1, Duration.ofHours(2)),
                                  Message.delayedOrdered("far-ordered".getBytes(StandardCharsets.UTF_8), 1, "far", 0L,
                                                         Duration.ofHours(2))));
            queue.consume((messageId, key, payload, payloadType) -> arrivals.putIfAbsent(new String(payload, StandardCharsets.UTF_8),
                                                                                         System.currentTimeMillis()),
                          ConsumerOptions.defaults());
            Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> queue.isStarted());
            // Past the takeover sweep, and past holeExpiry so nothing from the takeover is still being chased
            Thread.sleep(1_000L);

            // Each delayed message is followed by an undelayed one on its lane, so the cursor read returns a row above
            // it and steps over it, the way it does under traffic
            var enqueuedAt = System.currentTimeMillis();
            queue.enqueue(List.of(Message.delayed("soon".getBytes(StandardCharsets.UTF_8), 1, Duration.ofSeconds(1)),
                                  Message.of("now".getBytes(StandardCharsets.UTF_8), 1),
                                  Message.delayedOrdered("soon-ordered".getBytes(StandardCharsets.UTF_8), 1, keys.get(0), 0L,
                                                         Duration.ofSeconds(1)),
                                  Message.ordered("now-ordered".getBytes(StandardCharsets.UTF_8), 1, keys.get(1), 0L)));

            Awaitility.await().atMost(Duration.ofSeconds(8))
                      .until(() -> arrivals.containsKey("soon") && arrivals.containsKey("soon-ordered"));
            for (var body : List.of("soon", "soon-ordered")) {
                var waited = arrivals.get(body) - enqueuedAt;
                assertThat(waited).describedAs("%s must not arrive early", body).isGreaterThanOrEqualTo(900L);
                assertThat(waited).describedAs("%s must arrive when due, not at the next sweep", body).isLessThan(2_500L);
            }
            assertThat(arrivals).describedAs("the two-hour rows must stay where they are").doesNotContainKeys("far", "far-ordered");
        }
    }

    /**
     * A delayed message alone on a quiet shard, or alone on its ordered unit. The cursor read filters on visibility, so
     * a delayed row with nothing visible above it is not returned at all: no hole is booked, so nothing asks for the
     * shard's next due time, and the only wake-up left is the head sweep, backed off here to thirty seconds. The enqueue's
     * notification is what tells the owner something arrived; the read it causes must learn when that row comes due.
     */
    @Test
    void a_lone_delayed_message_on_a_quiet_shard_is_delivered_on_time() throws Exception {
        var queueId = (short) 3;
        ShardOwnedSchema.registerQueue(dataSource, queueId, 1);
        var settings = ShardOwnerSettings.builder()
                                         .setSweepInterval(Duration.ofSeconds(30))
                                         .setMaxSweepInterval(Duration.ofSeconds(30))
                                         .build();
        var arrivals = new ConcurrentHashMap<String, Long>();
        try (var queue = new PostgresqlMessageQueue(dataSource, queueId, 1, "delay-5", settings)) {
            queue.consume((messageId, key, payload, payloadType) -> arrivals.putIfAbsent(new String(payload, StandardCharsets.UTF_8),
                                                                                         System.currentTimeMillis()),
                          ConsumerOptions.defaults());
            Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> queue.isStarted());
            // Past the takeover pass and its sweep, so the shard is quiet and the next sweep is thirty seconds out
            Thread.sleep(1_000L);

            var enqueuedAt = System.currentTimeMillis();
            queue.enqueue(Message.delayed("lone".getBytes(StandardCharsets.UTF_8), 1, Duration.ofSeconds(1)));
            queue.enqueue(Message.delayedOrdered("lone-ordered".getBytes(StandardCharsets.UTF_8), 1, "lone-key", 0L,
                                                 Duration.ofSeconds(1)));

            // Waits past the due time without failing, so each lane is reported on its own
            var until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!(arrivals.containsKey("lone") && arrivals.containsKey("lone-ordered")) && System.nanoTime() < until) {
                Thread.sleep(20L);
            }
            for (var body : List.of("lone", "lone-ordered")) {
                assertThat(arrivals).describedAs("%s must arrive when due, not at the next sweep thirty seconds out", body)
                                    .containsKey(body);
                var waited = arrivals.get(body) - enqueuedAt;
                assertThat(waited).describedAs("%s must not arrive early", body).isGreaterThanOrEqualTo(900L);
                assertThat(waited).describedAs("%s must arrive when due, not at the next sweep", body).isLessThan(1_500L);
            }
        }
    }

    private static List<String> keysOnTheUnitOf(String key, int count) {
        var unit = ShardOwnedSchema.unitForKey(key, ShardOwnedSchema.ORDERED_UNITS);
        var keys = new ArrayList<String>();
        for (var candidate = 0; keys.size() < count; candidate++) {
            if (ShardOwnedSchema.unitForKey("key-" + candidate, ShardOwnedSchema.ORDERED_UNITS) == unit) {
                keys.add("key-" + candidate);
            }
        }
        return keys;
    }

    private static ShardOwnerSettings withHoleExpiry(Duration holeExpiry) {
        return ShardOwnerSettings.builder().setHoleExpiry(holeExpiry).build();
    }

    /**
     * The delay is applied by the server, which is what keeps it independent of the enqueueing node's
     * clock — the same rule every other durable moment in this engine follows. Checked structurally,
     * because with one clock in the test there is no skew to observe.
     */
    @Test
    void the_delay_is_applied_server_side() throws Exception {
        try (var queue = new PostgresqlMessageQueue(dataSource, QUEUE_ID, SHARD_COUNT, "delay-2")) {
            queue.enqueue(Message.delayed("d".getBytes(StandardCharsets.UTF_8), 1, Duration.ofMinutes(30)));

            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement(
                         "SELECT visible_at > now() + interval '25 minutes',"
                         + "       visible_at < now() + interval '35 minutes'"
                         + "  FROM " + ShardOwnedSchema.UNORDERED_TABLE + " WHERE queue_id = ?")) {
                statement.setShort(1, QUEUE_ID);
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                    assertThat(resultSet.getBoolean(1) && resultSet.getBoolean(2))
                            .describedAs("visible_at must be the server's now() plus the delay")
                            .isTrue();
                }
            }
        }
    }
}
