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

import dk.trustworks.essentials.components.workflows.*;
import dk.trustworks.essentials.components.workflows.engine.*;
import dk.trustworks.essentials.components.workflows.engine.HistoryEvent.*;
import dk.trustworks.essentials.components.workflows.upgrade.StepIdMap;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The instances view's per-page fold must give, for every stream a page touches, the same status as
 * {@link HistoryView#of} on the stream's history up to its newest event in the page, whatever the page boundaries,
 * redeliveries, cache evictions and upgrades.
 */
class InstanceViewFoldTest {
    private static final WorkflowType V1   = WorkflowType.of("Flow", 1);
    private static final WorkflowType V2   = WorkflowType.of("Flow", 2);
    private static final Instant      T0   = Instant.parse("2026-12-15T10:00:00Z");
    private static final StepId       PAY  = StepId.of("pay");
    private static final StepId       SHIP = StepId.of("ship");
    private static final StepId       SEND = StepId.of("send");

    private final Map<String, List<HistoryEvent>> streams = new HashMap<>();
    private final List<InstanceViewFold.PageEvent> log     = new ArrayList<>();
    private int                                    loads;

    private void append(String stream, HistoryEvent event) {
        var history = streams.computeIfAbsent(stream, s -> new ArrayList<>());
        log.add(new InstanceViewFold.PageEvent(stream, history.size(), event));
        history.add(event);
    }

    private List<HistoryEvent> load(String stream, long upTo) {
        loads++;
        var history = streams.getOrDefault(stream, List.of());
        return List.copyOf(history.subList(0, (int) Math.min(history.size(), upTo + 1)));
    }

    private List<InstanceViewFold.Folded> fold(InstanceViewFold fold, List<InstanceViewFold.PageEvent> page) {
        var folded = fold.fold(page, this::load);
        for (var entry : folded) {
            var upTo = page.stream().filter(e -> e.streamId().equals(entry.streamId())).mapToLong(InstanceViewFold.PageEvent::eventOrder).max().orElseThrow();
            var expected = HistoryView.of(streams.get(entry.streamId()).subList(0, (int) upTo + 1));
            var id = WorkflowId.of(entry.streamId());
            assertThat(entry.view().toStatus(id, 0)).as(entry.streamId() + " up to " + upTo).isEqualTo(expected.toStatus(id, 0));
            assertThat(entry.view().size()).isEqualTo(expected.size());
            assertThat(entry.view().isStopped()).isEqualTo(expected.isStopped());
        }
        return folded;
    }

    private static Instant at(int second) {
        return T0.plusSeconds(second);
    }

    private static ActivityScheduled scheduled(StepId step, int second) {
        return new ActivityScheduled(step, "activity", "request", ActivityOptions.defaults(), at(second));
    }

    private void typicalLifecycle(String stream, int t) {
        append(stream, new WorkflowStarted(V1, "in", at(t)));
        append(stream, scheduled(PAY, t + 1));
        append(stream, new ActivityStarted(PAY, 1, "w", at(t + 30), at(t + 2)));
        append(stream, new ActivityAttemptFailed(PAY, 1, new Failure("java.lang.IllegalStateException", "boom", false), at(t + 5), at(t + 3)));
        append(stream, new ActivityStarted(PAY, 2, "w", at(t + 30), at(t + 5)));
        append(stream, new ActivityCompleted(PAY, "paid", at(t + 6)));
        append(stream, new TimerStarted(TimerId.of("wait"), at(t + 60), at(t + 6)));
        append(stream, new TimerFired(TimerId.of("wait"), at(t + 60)));
        append(stream, scheduled(SHIP, t + 61));
        append(stream, new ActivityCompleted(SHIP, "shipped", at(t + 62)));
        append(stream, new WorkflowCompleted("done", at(t + 63)));
    }

    @Test
    void a_stream_seen_from_its_first_event_is_folded_from_the_page_events_alone_and_a_stopped_one_leaves_the_cache() {
        typicalLifecycle("a", 0);
        var fold = new InstanceViewFold();
        for (int i = 0; i < log.size(); i += 3) {
            fold(fold, log.subList(i, Math.min(log.size(), i + 3)));
        }
        assertThat(loads).isZero();
        assertThat(fold.fullLoads()).isZero();
        assertThat(fold.cached()).isZero();
    }

    @Test
    void a_redelivered_page_a_cache_miss_and_a_gap_fall_back_to_the_full_read() {
        typicalLifecycle("a", 0);
        var fold = new InstanceViewFold();
        fold(fold, log.subList(0, 4));
        fold(fold, log.subList(0, 4)); // redelivered from the stream's first event: folded from the page alone
        assertThat(loads).isZero();
        fold(fold, log.subList(4, 6));
        fold(fold, log.subList(4, 6)); // redelivered: the cached view is already past the page's first event
        assertThat(loads).isEqualTo(1);

        fold.clear();
        fold(fold, log.subList(6, 7)); // cache miss mid-stream
        assertThat(loads).isEqualTo(2);

        fold(fold, List.of(log.get(7), log.get(9))); // not one contiguous run
        assertThat(loads).isEqualTo(3);
    }

    @Test
    void an_upgrade_in_the_page_refolds_the_whole_history_and_events_after_it_fold_again() {
        append("u", new WorkflowStarted(V1, "in", at(0)));
        append("u", scheduled(PAY, 1));
        append("u", new ActivityCompleted(PAY, "paid", at(2)));
        append("u", scheduled(SHIP, 3));
        append("u", new WorkflowUpgraded(V1, V2, StepIdMap.builder().rename("ship", "send").build(), at(4)));
        append("u", new ActivityCompleted(SEND, "sent", at(5)));
        append("u", scheduled(StepId.of("notify"), 6));
        var fold = new InstanceViewFold();
        fold(fold, log.subList(0, 4));
        assertThat(loads).isZero();
        fold(fold, log.subList(4, 5));
        assertThat(loads).isEqualTo(1);
        fold(fold, log.subList(5, 7));
        assertThat(loads).isEqualTo(1);
    }

    @Test
    void a_full_cache_evicts_the_least_recently_used_view() {
        typicalLifecycle("a", 0);
        typicalLifecycle("b", 100);
        var fold = new InstanceViewFold(1);
        var a = log.stream().filter(e -> e.streamId().equals("a")).toList();
        var b = log.stream().filter(e -> e.streamId().equals("b")).toList();
        fold(fold, a.subList(0, 2));
        fold(fold, b.subList(0, 2)); // evicts a
        fold(fold, a.subList(2, 4));
        assertThat(loads).isEqualTo(1);
        assertThat(fold.cached()).isEqualTo(1);
    }

    @Test
    void any_paging_of_interleaved_streams_gives_the_views_of_the_full_reads() {
        var random = new Random(4711);
        for (int s = 0; s < 40; s++) {
            var stream = "wf-" + s;
            switch (s % 4) {
                case 0 -> typicalLifecycle(stream, s);
                case 1 -> {
                    append(stream, new WorkflowStarted(V1, "in", at(s), "key-" + s));
                    append(stream, scheduled(PAY, s + 1));
                    append(stream, new CancelRequested("stop", at(s + 2)));
                    append(stream, new ActivityFailed(PAY, new Failure(null, "no", true), at(s + 3)));
                    append(stream, new SignalReceived("go", at(s + 4)));
                    append(stream, new WorkflowFailed("cancelled", at(s + 5), false));
                    append(stream, new FactIgnored(new Fact.SignalReceived("late"), "stopped", at(s + 6)));
                }
                case 2 -> {
                    append(stream, new WorkflowStarted(V1, "in", at(s)));
                    append(stream, scheduled(SHIP, s + 1));
                    append(stream, new WorkflowDiverged("changed", at(s + 2)));
                    append(stream, new WorkflowUpgraded(V1, V2, StepIdMap.builder().rename("ship", "send").build(), at(s + 3)));
                    append(stream, new WorkflowResumed("fixed", at(s + 4)));
                    append(stream, new ActivityCompleted(SEND, "sent", at(s + 5)));
                    append(stream, new TimerStarted(TimerId.of("t"), at(s + 100), at(s + 6)));
                    append(stream, new TimerCancelled(TimerId.of("t"), at(s + 7)));
                    append(stream, new WorkflowTerminated("enough", at(s + 8)));
                }
                default -> {
                    append(stream, scheduled(PAY, s)); // no WorkflowStarted yet: no status
                    append(stream, new WorkflowStarted(V1, "in", at(s + 1)));
                    append(stream, new WorkflowContinuedAsNew("next", 1, at(s + 2)));
                }
            }
        }
        // interleave the streams, keeping each stream's own order
        var perStream = new LinkedHashMap<String, Deque<InstanceViewFold.PageEvent>>();
        log.forEach(e -> perStream.computeIfAbsent(e.streamId(), x -> new ArrayDeque<>()).add(e));
        var interleaved = new ArrayList<InstanceViewFold.PageEvent>();
        var open = new ArrayList<>(perStream.values());
        while (!open.isEmpty()) {
            var next = open.get(random.nextInt(open.size()));
            interleaved.add(next.poll());
            if (next.isEmpty()) {
                open.remove(next);
            }
        }
        for (var capacity : List.of(0, 3, InstanceViewFold.DEFAULT_CAPACITY)) {
            var fold = new InstanceViewFold(capacity);
            var i = 0;
            while (i < interleaved.size()) {
                var size = 1 + random.nextInt(12);
                var page = interleaved.subList(i, Math.min(interleaved.size(), i + size));
                fold(fold, page);
                if (random.nextInt(5) == 0) {
                    fold(fold, page); // a rolled-back page is delivered again
                }
                if (random.nextInt(20) == 0) {
                    fold.clear();
                }
                i += size;
            }
        }
    }
}
