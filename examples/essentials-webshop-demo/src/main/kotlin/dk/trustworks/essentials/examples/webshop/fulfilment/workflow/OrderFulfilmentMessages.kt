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

package dk.trustworks.essentials.examples.webshop.fulfilment.workflow

import dk.trustworks.essentials.examples.webshop.sales.types.OrderId
import dk.trustworks.essentials.types.Amount
import java.time.Duration

/*
 * Everything the order fulfilment workflow sends and receives: its input, the request and result of each activity,
 * the signals that wake it, and its result. Every class here is written into the workflow's history as JSON, so a
 * rename or a removed property is a change to a persisted contract - add, never rename.
 */

// ---- Input and result -------------------------------------------------------------------------------------------

/**
 * Started once per placed order (by [OrderFulfilmentSignals]), with the order id as the workflow id.
 *
 * [reAskCaptureAfter] is how long to wait for the gateway's webhook before asking the gateway directly. It is in
 * the input, not read from configuration inside the workflow, because a definition must decide the same way on
 * every re-run: a value that changes with a redeploy would change the past.
 */
data class FulfilOrder(val orderId: OrderId, val reAskCaptureAfter: Duration)

/** How an order's fulfilment ended. */
enum class FulfilmentOutcome {
    /** The parcel left the warehouse. */
    SHIPPED,

    /** The card issuer declined the hold; a person cancels the order from the shop page. */
    HOLD_DECLINED,

    /** A person cancelled the order before it was packed. */
    CANCELLED,

    /** The issuer refused to settle after the parcel was packed: the parcel stays, nothing ships. */
    CAPTURE_FAILED
}

// ---- Activities: request -> result ------------------------------------------------------------------------------

/** Read the order's total and payment method (they live on the basket's and the order's streams, not on `OrderPlaced`). */
data class LookUpPaymentTerms(val orderId: OrderId)
data class PaymentTerms(val total: Amount, val byCard: Boolean)

/** Ask the card network to reserve the total, and record its answer (`CreditCardHoldPlaced` or `CreditCardHoldRejected`). */
data class PlaceHold(val orderId: OrderId, val amount: Amount)
data class HoldAnswer(val authorized: Boolean)

/** Record that we are about to ask for the money (`FundsCaptureRequested`, carrying the idempotency key). */
data class RecordCaptureRequest(val orderId: OrderId, val amount: Amount)

/** Ask the gateway for the money. It accepts at once and answers later, on the webhook. */
data class RequestCapture(val orderId: OrderId, val amount: Amount)

/** No answer came in time: ask the gateway what it knows, record a settled outcome, re-send a request it never got. */
data class AskGatewayAboutCapture(val orderId: OrderId, val amount: Amount)

/** The result of an activity whose effect is an event, or a call, rather than a value the workflow reads. */
data class Done(val note: String = "")

// ---- Signals ----------------------------------------------------------------------------------------------------

/** What the warehouse's side of the order did next: packed it, or a person cancelled it first. */
sealed interface WarehouseDecision {
    data class Packed(val orderId: OrderId) : WarehouseDecision
    data class Cancelled(val orderId: OrderId, val reason: String) : WarehouseDecision
}

/** The capture's outcome, recorded as `FundsCaptured` or `FundsCaptureFailed` - from the webhook or from a re-ask. */
sealed interface CaptureSettled {
    data class Captured(val orderId: OrderId, val gatewayReference: String) : CaptureSettled
    data class Failed(val orderId: OrderId, val reason: String) : CaptureSettled
}

/** The parcel left (`OrderShipped`). */
data class Shipped(val orderId: OrderId, val trackingNumber: String)
