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

import dk.trustworks.essentials.components.workflows.engine.*;

import java.util.*;

import static dk.trustworks.essentials.shared.FailFast.*;

/**
 * The instances view's per-page fold of one workflow type (phase 11, Q1.1): turns a page of history events into one
 * {@link StatusView} per stream the page touches, each covering the stream up to its newest event in the page and
 * equal to {@link StatusView#of} of that prefix of the history.
 * <p>
 * It keeps the views it built in a bounded, least-recently-used cache. The bound is a number of views, so a view must
 * stay small: a {@link StatusView} holds no payload and drops a step once it closes. It is a pure function of the
 * first {@link StatusView#size()} events of a stream, and a stream's events never change once appended, so a cached
 * view stays valid whatever happens to the page transaction that built it. When a stream's events in the page directly
 * follow its cached view, they are folded onto it ({@link StatusView#extend}) with no read; a stream whose first event
 * in the page is its first event (event order 0) starts from an empty view. Every other case loads the stream's
 * history up to its newest event in the page, exactly as before: a cache miss (after a restart, a failover, an eviction
 * or a rebuild), a redelivered page (the cached view is already past the page's first event), events that are not one
 * contiguous run, and a {@link HistoryEvent.WorkflowUpgraded} in the page, which re-maps the history before it.
 * A stopped instance (see {@link StatusView#isStopped()}) leaves the cache: later events of it are rare.
 * <p>
 * One fold runs at a time per type (the projection is exclusive and single-threaded); the methods are synchronized
 * only so {@link #clear()} from a rebuild is safe.
 */
final class InstanceViewFold {
    /** The most views kept per workflow type */
    static final int DEFAULT_CAPACITY = 10_000;

    /** Loads a stream's history up to and including an event order; the full read the fold falls back to */
    @FunctionalInterface
    interface HistoryLoader {
        List<HistoryEvent> load(String streamId, long upToEventOrder);
    }

    /** One event of a page: its stream, its event order in the stream (0-based) and the history record */
    record PageEvent(String streamId, long eventOrder, HistoryEvent event) {
        PageEvent {
            requireNonNull(streamId, "No streamId provided");
            requireNonNull(event, "No event provided");
        }
    }

    /** A stream's view after its newest event in the page */
    record Folded(String streamId, StatusView view) {
    }

    private final int                     capacity;
    private final Map<String, StatusView> views;
    private long                          fullLoads;

    InstanceViewFold() {
        this(DEFAULT_CAPACITY);
    }

    InstanceViewFold(int capacity) {
        requireTrue(capacity >= 0, "capacity must be >= 0");
        this.capacity = capacity;
        this.views = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, StatusView> eldest) {
                return size() > InstanceViewFold.this.capacity;
            }
        };
    }

    /**
     * @return one entry per stream in {@code events}, in the order each stream first appears in the page
     */
    synchronized List<Folded> fold(List<PageEvent> events, HistoryLoader loader) {
        requireNonNull(events, "No events provided");
        requireNonNull(loader, "No loader provided");
        var byStream = new LinkedHashMap<String, List<PageEvent>>();
        for (var event : events) {
            byStream.computeIfAbsent(event.streamId(), s -> new ArrayList<>(4)).add(event);
        }
        var folded = new ArrayList<Folded>(byStream.size());
        for (var entry : byStream.entrySet()) {
            var streamId = entry.getKey();
            var tail = entry.getValue();
            tail.sort(Comparator.comparingLong(PageEvent::eventOrder));
            var first = tail.getFirst().eventOrder();
            var last = tail.getLast().eventOrder();
            // removed while it is folded: a failure part-way never leaves a half-extended view behind
            var view = views.remove(streamId);
            if (last - first + 1 == tail.size()) {
                if (view == null || view.size() != first) {
                    view = first == 0 ? StatusView.of(List.of()) : null;
                }
                if (view != null && !view.extend(tail.stream().map(PageEvent::event).toList())) {
                    view = null;
                }
            } else {
                view = null;
            }
            if (view == null) {
                fullLoads++;
                view = StatusView.of(loader.load(streamId, last));
            }
            folded.add(new Folded(streamId, view));
            if (!view.isStopped() && capacity > 0) {
                views.put(streamId, view);
            }
        }
        return folded;
    }

    /** Forgets every cached view (a rebuild) */
    synchronized void clear() {
        views.clear();
    }

    /** @return how many streams were folded from a full history read; for tests */
    synchronized long fullLoads() {
        return fullLoads;
    }

    /** @return how many views are cached; for tests */
    synchronized int cached() {
        return views.size();
    }
}
