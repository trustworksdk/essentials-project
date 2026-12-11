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

package dk.trustworks.essentials.components.distributed.fencedlock.postgresql;

import dk.trustworks.essentials.components.foundation.fencedlock.*;
import dk.trustworks.essentials.components.foundation.test.EssentialsTestContainers;
import dk.trustworks.essentials.components.foundation.transaction.jdbi.JdbiUnitOfWorkFactory;
import org.awaitility.Awaitility;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.postgres.PostgresPlugin;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LockSpreading}: three lock managers that each ask for the same locks asynchronously, as three instances of an
 * application with exclusive event processors do.
 * <p>
 * The control: without spreading, the instance that asks first takes every free lock. With it, the locks spread over
 * the instances, and when one instance stops, its locks spread over the survivors rather than landing on one.
 */
@Testcontainers
class PostgresqlFencedLockSpreadingIT {
    private static final int      LOCKS                      = 30;
    private static final Duration LOCK_TIME_OUT              = Duration.ofSeconds(3);
    private static final Duration LOCK_CONFIRMATION_INTERVAL = Duration.ofMillis(500);
    private static final Duration REBALANCE_INTERVAL         = Duration.ofMillis(500);
    /**
     * Of the {@link #LOCKS} lock names, how many have node2 as preferred owner when node1 and node2 are the members
     * (rendezvous hashing, see {@link LockSpreading})
     */
    private static final int      LOCKS_PREFERRED_BY_NODE2   = 15;

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = EssentialsTestContainers.postgres("lock-db");

    private final List<PostgresqlFencedLockManager>   managers = new ArrayList<>();
    /**
     * Lock name to the instance id of the manager whose callback holds it now
     */
    private final Map<String, String>                 holders  = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        jdbi().useHandle(handle -> handle.execute("DROP TABLE IF EXISTS " + PostgresqlFencedLockStorage.DEFAULT_FENCED_LOCKS_TABLE_NAME));
    }

    @AfterEach
    void tearDown() {
        managers.forEach(manager -> {
            for (var index = 0; index < LOCKS; index++) {
                manager.cancelAsyncLockAcquiring(lockName(index));
            }
            manager.stop();
        });
    }

    @Test
    void without_spreading_the_instance_that_asks_first_takes_every_free_lock() {
        startManagers(false);
        // node1 takes every lock before the others ask. Asking at the same moment is not "first": each manager's first
        // acquire attempts run at once on its own pool, so node2's attempts race node1's for whichever locks node1 has not
        // reached yet (seen on CI: 23/7)
        acquireAllLocksAsync(managers.getFirst());
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> holders.size() == LOCKS);
        managers.subList(1, managers.size()).forEach(this::acquireAllLocksAsync);

        // Without spreading a held lock is never handed over: node2 and node3 ask on every confirmation tick and get none
        Awaitility.await().during(LOCK_CONFIRMATION_INTERVAL.multipliedBy(4)).atMost(Duration.ofSeconds(10))
                  .until(() -> locksHeldBy().equals(Map.of("node1", LOCKS)));
        assertThat(locksHeldBy()).as("locks held per instance").containsExactly(Map.entry("node1", LOCKS));
    }

    @Test
    void with_spreading_free_locks_spread_over_the_instances_and_a_stopped_instances_locks_over_the_survivors() {
        startManagers(true);
        // Every instance has joined and read the others before the first lock is asked for
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> membershipRows() == managers.size());
        sleep(LOCK_CONFIRMATION_INTERVAL.multipliedBy(2));
        managers.forEach(this::acquireAllLocksAsync);

        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> holders.size() == LOCKS);
        var spread = locksHeldBy();
        assertThat(spread).as("locks held per instance").containsOnlyKeys("node1", "node2", "node3");
        spread.values().forEach(held -> assertThat(held).as("locks held per instance: %s", spread).isGreaterThanOrEqualTo(LOCKS / 6));

        var stopped = managers.removeLast();
        for (var index = 0; index < LOCKS; index++) {
            stopped.cancelAsyncLockAcquiring(lockName(index));
        }
        stopped.stop();
        var stoppedHeld = spread.get("node3");
        Awaitility.await().atMost(Duration.ofSeconds(20))
                  .until(() -> holders.size() == LOCKS && !holders.containsValue("node3"));
        var afterStop = locksHeldBy();
        System.out.printf("%nLock spreading: %s, after node3 stopped: %s%n%n", spread, afterStop);
        assertThat(afterStop).as("locks held per instance after node3 stopped").containsOnlyKeys("node1", "node2");
        assertThat(afterStop.get("node1") - spread.get("node1"))
                .as("node3's %d locks went to both survivors: before %s, after %s", stoppedHeld, spread, afterStop)
                .isPositive();
        assertThat(afterStop.get("node2") - spread.get("node2"))
                .as("node3's %d locks went to both survivors: before %s, after %s", stoppedHeld, spread, afterStop)
                .isPositive();
    }

    @Test
    void with_rebalancing_locks_the_first_instance_took_move_to_instances_that_start_after_it() {
        var first = startManager(1, true);
        acquireAllLocksAsync(first);
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> holders.size() == LOCKS);
        assertThat(locksHeldBy()).as("locks held while only node1 runs").containsOnlyKeys("node1");

        acquireAllLocksAsync(startManager(2, true));
        acquireAllLocksAsync(startManager(3, true));
        // Rebalancing converges on every lock held by its preferred owner: the same spread as when all three were up before
        // the first lock was asked for (with_spreading_free_locks_spread_..., 10/9/11 for these lock names)
        var startedAt = System.nanoTime();
        Awaitility.await().atMost(Duration.ofSeconds(60))
                  .until(() -> holders.size() == LOCKS && locksHeldBy().equals(Map.of("node1", 10, "node2", 9, "node3", 11)));
        System.out.printf("%nLock spreading after a staggered start converged after %d ms: %s%n%n",
                          Duration.ofNanos(System.nanoTime() - startedAt).toMillis(), locksHeldBy());
    }

    @Test
    void a_lock_whose_preferred_owner_never_takes_it_is_taken_back_and_not_released_again_while_the_membership_stands() {
        // node1 takes every lock while it is the only member, so it holds all the locks node2 will prefer without having
        // taken any of them through the grace (a lock taken through the grace counts as one its preferred owner did not
        // take, and is not released). Started together instead, which locks node1 releases would depend on whether its
        // first acquire ticks ran before its first membership read expired - anything from none to all of them
        var first    = startManager(1, true);
        var releases = new ConcurrentHashMap<String, List<Long>>();
        acquireAllLocksAsync(first, lock -> releases.computeIfAbsent(lock.getName().toString(), name -> new CopyOnWriteArrayList<>()).add(System.nanoTime()));
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> holders.size() == LOCKS);
        assertThat(locksHeldBy()).as("locks held while only node1 runs").containsOnlyKeys("node1");

        var startedAt = System.nanoTime();
        startManager(2, true); // a member that never asks for the locks

        // node1 releases each lock node2 prefers once - one per rebalance interval, so this takes at least
        // LOCKS_PREFERRED_BY_NODE2 intervals, longer when the acquire ticks run late - and takes each back after the grace
        Awaitility.await().atMost(Duration.ofSeconds(30))
                  .until(() -> releases.size() == LOCKS_PREFERRED_BY_NODE2 && holders.size() == LOCKS);
        // ... and does not release any of them again while the membership stands: a lock not held back would be released
        // again at the next rebalance slot, at most an interval and an acquire tick away
        Awaitility.await().during(REBALANCE_INTERVAL.multipliedBy(3)).atMost(Duration.ofSeconds(10))
                  .until(() -> holders.size() == LOCKS && releaseCount(releases) == LOCKS_PREFERRED_BY_NODE2);
        assertThat(locksHeldBy()).containsOnlyKeys("node1");
        releases.forEach((lock, at) -> assertThat(at).as("releases of %s to a preferred owner that never takes it", lock).hasSize(1));
        System.out.printf("%nReleases of locks nobody else takes, %d ms after node2 joined: %d releases of %d locks%n%n",
                          Duration.ofNanos(System.nanoTime() - startedAt).toMillis(), releaseCount(releases), releases.size());
    }

    private static int releaseCount(Map<String, List<Long>> releases) {
        return releases.values().stream().mapToInt(List::size).sum();
    }

    private void startManagers(boolean spreadLocks) {
        for (var node = 1; node <= 3; node++) {
            startManager(node, spreadLocks);
        }
    }

    private PostgresqlFencedLockManager startManager(int node, boolean spreadLocks) {
        var jdbi = jdbi();
        var manager = PostgresqlFencedLockManager.builder()
                                                 .setJdbi(jdbi)
                                                 .setUnitOfWorkFactory(new JdbiUnitOfWorkFactory(jdbi))
                                                 .setLockManagerInstanceId("node" + node)
                                                 .setLockTimeOut(LOCK_TIME_OUT)
                                                 .setLockConfirmationInterval(LOCK_CONFIRMATION_INTERVAL)
                                                 .setSpreadLocks(spreadLocks)
                                                 .setSpreadLocksRebalanceInterval(REBALANCE_INTERVAL)
                                                 .build();
        manager.start();
        managers.add(manager);
        return manager;
    }

    private void acquireAllLocksAsync(PostgresqlFencedLockManager manager) {
        acquireAllLocksAsync(manager, lock -> {
        });
    }

    private void acquireAllLocksAsync(PostgresqlFencedLockManager manager, java.util.function.Consumer<FencedLock> onReleased) {
        for (var index = 0; index < LOCKS; index++) {
            manager.acquireLockAsync(lockName(index),
                                     LockCallback.builder()
                                                 .onLockAcquired(lock -> holders.put(lock.getName().toString(), lock.getLockedByLockManagerInstanceId()))
                                                 .onLockReleased(lock -> {
                                                     holders.remove(lock.getName().toString(), manager.getLockManagerInstanceId());
                                                     onReleased.accept(lock);
                                                 })
                                                 .build());
        }
    }

    private Map<String, Integer> locksHeldBy() {
        return holders.values().stream().collect(Collectors.groupingBy(holder -> holder, TreeMap::new, Collectors.summingInt(holder -> 1)));
    }

    private long membershipRows() {
        return jdbi().withHandle(handle -> handle.createQuery("SELECT count(*) FROM " + PostgresqlFencedLockStorage.DEFAULT_FENCED_LOCKS_TABLE_NAME
                                                                      + " WHERE lock_name LIKE '" + LockSpreading.MEMBERSHIP_LOCK_NAME_PREFIX + "%' AND locked_by_lockmanager_instance_id IS NOT NULL")
                                                 .mapTo(Long.class)
                                                 .one());
    }

    private static LockName lockName(int index) {
        return LockName.of("lock-" + index);
    }

    private static Jdbi jdbi() {
        var jdbi = Jdbi.create(postgreSQLContainer.getJdbcUrl(), postgreSQLContainer.getUsername(), postgreSQLContainer.getPassword());
        jdbi.installPlugin(new PostgresPlugin());
        return jdbi;
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
