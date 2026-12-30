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

package dk.trustworks.essentials.examples.trading.orders.external_systems.exchange;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

import java.lang.annotation.*;

/**
 * Gates the beans of the {@link OrderExecution} workflow: the event-log engine, durable workflows on, and
 * {@code trading-demo.orders.execution=workflow} - all three set by the {@code workflows} profile with {@code event-log}.
 * {@link ExchangeOrderRouterEventLogReaction} and {@code OrderLedgerEventLogReaction} carry the negation of the last
 * one, so exactly one of the two flows runs.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Documented
@ConditionalOnExpression("'${trading-demo.engine:classic}' == 'event-log' and '${essentials.workflows.enabled:false}' == 'true' and '${trading-demo.orders.execution:router}' == 'workflow'")
public @interface OrderExecutionWorkflow {
    /** The property that hands the order flow to the workflow */
    String PROPERTY = "trading-demo.orders.execution";
}
