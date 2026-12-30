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

package dk.trustworks.essentials.examples.webshop.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty

/**
 * The property that picks how the order flow after placement is run - hold, capture, the re-ask of an unanswered
 * capture:
 *
 * - `processors` (the default): the event processors `HoldFundsOnOrderPlacedPolicy`,
 *   `CaptureFundsWhenPackagedPolicy` and the scheduled `CaptureReconciler`;
 * - `workflow` (the `workflow` profile): the durable workflow `OrderFulfilment`.
 *
 * Both record the same events through the same deciders, so every view, the shop page and the Kafka publication are
 * the same either way. Never switch a database with orders in flight: neither version takes over the other's.
 */
const val ORDER_FLOW_PROPERTY = "webshop-demo.order-flow"

/** On a bean of the durable workflow version of the order flow: present only with `webshop-demo.order-flow=workflow`. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(name = [ORDER_FLOW_PROPERTY], havingValue = "workflow")
annotation class WorkflowOrderFlow

/** On a bean of the event-processor version of the order flow: present unless `webshop-demo.order-flow=workflow`. */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(name = [ORDER_FLOW_PROPERTY], havingValue = "processors", matchIfMissing = true)
annotation class ProcessorOrderFlow
