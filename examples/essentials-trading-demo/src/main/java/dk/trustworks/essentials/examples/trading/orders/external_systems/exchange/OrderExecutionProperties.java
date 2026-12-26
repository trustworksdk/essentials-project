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

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The timings the {@link OrderExecution} workflow runs on, carried in each instance's input by {@link OrderExecutionFeed}
 * (a definition takes no configuration). Read when an order is placed: a change applies to orders placed afterwards.
 */
@OrderExecutionWorkflow
@Component
@ConfigurationProperties(prefix = "trading-demo.orders.execution-workflow")
public class OrderExecutionProperties {
    /** For a LIMIT order: the wait before the first resubmission to an unreachable exchange; it doubles before each further one */
    private Duration submitInitialBackoff       = Duration.ofSeconds(2);
    /** For a LIMIT order: the longest wait between two submissions */
    private Duration submitMaxBackoff           = Duration.ofSeconds(30);
    /** For a LIMIT order: submissions in total, the first included, before the order is rejected EXCHANGE_UNAVAILABLE (2+4+8+16+30+30+30 s of waits) */
    private int      submitAttempts             = 8;
    /**
     * For a MARKET order: the wait before the first resubmission to an unreachable exchange; it doubles before each
     * further one. Short on purpose, as the router's: a market order submitted late fills at a price the customer never
     * saw (see {@link OrderExecution})
     */
    private Duration marketSubmitInitialBackoff = Duration.ofMillis(250);
    /** For a MARKET order: the longest wait between two submissions */
    private Duration marketSubmitMaxBackoff     = Duration.ofSeconds(2);
    /** For a MARKET order: submissions in total, the first included, before the order is rejected EXCHANGE_UNAVAILABLE (0.25+0.5+1 s of waits) */
    private int      marketSubmitAttempts       = 4;
    /** How long after placing a DAY order the workflow cancels it at the exchange if it is still open: a safety net only, the exchange expires its own DAY orders */
    private Duration daySafetyNet         = Duration.ofHours(24);

    public Duration getSubmitInitialBackoff() {
        return submitInitialBackoff;
    }

    public void setSubmitInitialBackoff(Duration submitInitialBackoff) {
        this.submitInitialBackoff = submitInitialBackoff;
    }

    public Duration getSubmitMaxBackoff() {
        return submitMaxBackoff;
    }

    public void setSubmitMaxBackoff(Duration submitMaxBackoff) {
        this.submitMaxBackoff = submitMaxBackoff;
    }

    public int getSubmitAttempts() {
        return submitAttempts;
    }

    public void setSubmitAttempts(int submitAttempts) {
        this.submitAttempts = submitAttempts;
    }

    public Duration getMarketSubmitInitialBackoff() {
        return marketSubmitInitialBackoff;
    }

    public void setMarketSubmitInitialBackoff(Duration marketSubmitInitialBackoff) {
        this.marketSubmitInitialBackoff = marketSubmitInitialBackoff;
    }

    public Duration getMarketSubmitMaxBackoff() {
        return marketSubmitMaxBackoff;
    }

    public void setMarketSubmitMaxBackoff(Duration marketSubmitMaxBackoff) {
        this.marketSubmitMaxBackoff = marketSubmitMaxBackoff;
    }

    public int getMarketSubmitAttempts() {
        return marketSubmitAttempts;
    }

    public void setMarketSubmitAttempts(int marketSubmitAttempts) {
        this.marketSubmitAttempts = marketSubmitAttempts;
    }

    public Duration getDaySafetyNet() {
        return daySafetyNet;
    }

    public void setDaySafetyNet(Duration daySafetyNet) {
        this.daySafetyNet = daySafetyNet;
    }
}
