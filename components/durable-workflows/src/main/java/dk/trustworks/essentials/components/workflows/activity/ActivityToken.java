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

package dk.trustworks.essentials.components.workflows.activity;

import dk.trustworks.essentials.components.workflows.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Names one attempt of one step of one generation of a workflow instance: what an {@code AsyncActivity}'s result is
 * delivered with, through {@code DurableWorkflows.completeActivity(token, result)} or {@code failActivity(token, failure)}
 * (decision G105). {@link ActivityContext#token()} hands it to {@link AsyncActivity#begin}, which passes
 * {@link #toString()} to the other system, typically in a callback URL; the webhook gives it back to
 * {@link #parse(String)}.
 * <p>
 * The generation is what fences a late answer across {@code continueAsNew}: a polling workflow that continues as new
 * schedules the same step ids again from attempt 1, so a late result of generation n with the same step and attempt
 * must not be taken by generation n+1. A token of an older generation is recorded as ignored in that generation's
 * history; a stale attempt follows the attempt fencing of G37.
 * <p>
 * The string form is {@code wt1.<type>.<workflowId>.<generation>.<stepId>.<attempt>}, with the type name, workflow id
 * and step id in unpadded URL-safe Base64 (RFC 4648 section 5) of their UTF-8 bytes, so it needs no escaping in a URL
 * path or query. Treat it as opaque: it is not signed, so a webhook that is reachable from outside must authenticate
 * its caller itself.
 *
 * @param workflowType the workflow's type name
 * @param workflowId   the instance's id
 * @param generation   the instance's generation the attempt belongs to, 0 for the instance's first
 * @param stepId       the step's id
 * @param attempt      the attempt number, starting at 1
 */
public record ActivityToken(WorkflowName workflowType, WorkflowId workflowId, int generation, StepId stepId, int attempt) {
    private static final String         PREFIX  = "wt1";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    public ActivityToken {
        requireNonNull(workflowType, "No workflowType provided");
        requireNonNull(workflowId, "No workflowId provided");
        requireNonNull(stepId, "No stepId provided");
        if (generation < 0) {
            throw new IllegalArgumentException("generation must be 0 or more, was " + generation);
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be 1 or more, was " + attempt);
        }
    }

    /**
     * Reads a token from its {@link #toString()} form.
     *
     * @throws IllegalArgumentException when {@code token} is not one
     */
    public static ActivityToken parse(String token) {
        requireNonNull(token, "No token provided");
        var parts = token.split("\\.", -1);
        if (parts.length != 6 || !PREFIX.equals(parts[0])) {
            throw new IllegalArgumentException("Not an activity token: '" + token + "'");
        }
        try {
            return new ActivityToken(WorkflowName.of(decode(parts[1])), WorkflowId.of(decode(parts[2])), Integer.parseInt(parts[3]),
                                     StepId.of(decode(parts[4])), Integer.parseInt(parts[5]));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Not an activity token: '" + token + "': " + e.getMessage(), e);
        }
    }

    /**
     * @return the URL-safe string form that {@link #parse(String)} reads
     */
    @Override
    public String toString() {
        return PREFIX + "." + encode(workflowType.toString()) + "." + encode(workflowId.toString()) + "." + generation + "." +
               encode(stepId.toString()) + "." + attempt;
    }

    private static String encode(String value) {
        return ENCODER.encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException("empty part");
        }
        return new String(DECODER.decode(value), StandardCharsets.UTF_8);
    }
}
