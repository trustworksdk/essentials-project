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

package dk.trustworks.essentials.reactive;

import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class LocalEventBusSubscriberOrderTest {
    private final LocalEventBus eventBus = LocalEventBus.builder().busName("OrderTestBus").build();
    private final List<String>  calls    = new ArrayList<>();

    @AfterEach
    void stopEventBus() {
        eventBus.stop();
    }

    @Test
    void sync_subscribers_are_called_lowest_order_first_whatever_order_they_were_added_in() {
        eventBus.addSyncSubscriber(new Last(calls))
                .addSyncSubscriber(new First(calls))
                .addSyncSubscriber(event -> calls.add("unannotated"));

        eventBus.publish("event");

        assertThat(calls).containsExactly("first", "unannotated", "last");
    }

    @Test
    void sync_subscribers_with_the_same_order_are_called_in_the_order_they_were_added() {
        eventBus.addSyncSubscriber(event -> calls.add("a"))
                .addSyncSubscriber(new ExplicitDefault(calls))
                .addSyncSubscriber(event -> calls.add("b"));

        eventBus.publish("event");

        assertThat(calls).containsExactly("a", "explicit default", "b");
    }

    @Test
    void the_order_is_found_on_a_class_based_proxy() {
        var proxyFactory = new ProxyFactory(new First(calls));
        proxyFactory.setProxyTargetClass(true);
        var proxy = (EventHandler) proxyFactory.getProxy();
        assertThat(proxy.getClass()).isNotEqualTo(First.class);
        eventBus.addSyncSubscriber(event -> calls.add("unannotated"))
                .addSyncSubscriber(proxy);

        eventBus.publish("event");

        assertThat(calls).containsExactly("first", "unannotated");
    }

    @Test
    void a_subscriber_added_twice_is_called_once_and_a_removed_one_not_at_all() {
        var first = new First(calls);
        var last  = new Last(calls);
        eventBus.addSyncSubscriber(first).addSyncSubscriber(first).addSyncSubscriber(last).removeSyncSubscriber(last);

        eventBus.publish("event");

        assertThat(calls).containsExactly("first");
        assertThat(eventBus.hasSyncSubscriber(first)).isTrue();
        assertThat(eventBus.hasSyncSubscriber(last)).isFalse();
    }

    @EventHandlerOrder(1)
    static class First implements EventHandler {
        private final List<String> calls;

        First(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public void handle(Object event) {
            calls.add("first");
        }
    }

    @EventHandlerOrder
    record ExplicitDefault(List<String> calls) implements EventHandler {
        @Override
        public void handle(Object event) {
            calls.add("explicit default");
        }
    }

    @EventHandlerOrder(20)
    record Last(List<String> calls) implements EventHandler {
        @Override
        public void handle(Object event) {
            calls.add("last");
        }
    }
}
