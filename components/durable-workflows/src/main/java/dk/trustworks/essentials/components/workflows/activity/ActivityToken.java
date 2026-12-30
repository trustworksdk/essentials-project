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
 * history; a stale attempt follows the attempt fencing of G37. A token stays valid after its attempt has ended, but of
 * the answers it brings that are ignored only the first is recorded.
 * <p>
 * Two string forms, both URL-safe (no escaping in a URL path or query), with the type name, workflow id and step id in
 * unpadded URL-safe Base64 (RFC 4648 section 5) of their UTF-8 bytes:
 * <ul>
 *     <li>unsigned: {@code wt1.<type>.<workflowId>.<generation>.<stepId>.<attempt>}, when the engine has no
 *     {@link ActivityTokenKeys};</li>
 *     <li>signed (G111): {@code wt2.<keyId>.<type>.<workflowId>.<generation>.<stepId>.<attempt>.<mac>}, where
 *     {@code mac} is the Base64url HMAC-SHA256 of everything before its dot, made by {@link ActivityTokenSigner} with
 *     the key {@code keyId} names. An engine with keys accepts only a signed token whose MAC verifies.</li>
 * </ul>
 * Treat either as opaque. The ids are usually guessable business keys: an unsigned token can be forged by anyone who
 * can reach the webhook, so a webhook that is reachable from outside should authenticate its caller in any case.
 *
 * @param workflowType the workflow's type name
 * @param workflowId   the instance's id
 * @param generation   the instance's generation the attempt belongs to, 0 for the instance's first
 * @param stepId       the step's id
 * @param attempt      the attempt number, starting at 1
 * @param signature    the signature of a signed token; {@code null} for an unsigned one (see {@link #isSigned()})
 */
public record ActivityToken(WorkflowName workflowType, WorkflowId workflowId, int generation, StepId stepId, int attempt, Signature signature) {
    static final         String         UNSIGNED_PREFIX = "wt1";
    static final         String         SIGNED_PREFIX   = "wt2";
    private static final Base64.Encoder ENCODER         = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER         = Base64.getUrlDecoder();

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
     * An unsigned token.
     */
    public ActivityToken(WorkflowName workflowType, WorkflowId workflowId, int generation, StepId stepId, int attempt) {
        this(workflowType, workflowId, generation, stepId, attempt, null);
    }

    /**
     * The key id and MAC of a signed token. Neither is secret: both are part of the token's string form.
     *
     * @param keyId the id of the {@link ActivityTokenKeys.Key} the token was signed with
     * @param mac   the HMAC-SHA256, unpadded URL-safe Base64
     */
    public record Signature(String keyId, String mac) {
        public Signature {
            requireNonNull(keyId, "No keyId provided");
            requireNonNull(mac, "No mac provided");
            if (keyId.isEmpty() || mac.isEmpty() || keyId.indexOf('.') >= 0 || mac.indexOf('.') >= 0) {
                throw new IllegalArgumentException("A signature's key id and mac are non-empty and contain no '.'");
            }
        }
    }

    /**
     * @return true when the token carries a signature ({@code wt2})
     */
    public boolean isSigned() {
        return signature != null;
    }

    /**
     * @return the same token without its signature
     */
    public ActivityToken unsigned() {
        return signature == null ? this : new ActivityToken(workflowType, workflowId, generation, stepId, attempt);
    }

    /**
     * Reads a token from its {@link #toString()} form, signed or not. It does not verify a signature: that is the
     * engine's ({@link ActivityTokenSigner#verify}).
     *
     * @throws IllegalArgumentException when {@code token} is not one. The exception has no cause and its message gives
     *                                  only the number of parts, never the token: a refused text can still hold a valid
     *                                  token, such as one followed by a newline
     */
    @SuppressWarnings("PMD.PreserveStackTrace") // the cause's message can repeat a part of the token
    public static ActivityToken parse(String token) {
        requireNonNull(token, "No token provided");
        var parts = token.split("\\.", -1);
        var signed = parts.length == 8 && SIGNED_PREFIX.equals(parts[0]);
        if (!signed && !(parts.length == 6 && UNSIGNED_PREFIX.equals(parts[0]))) {
            throw new IllegalArgumentException("Not an activity token (" + parts.length + " parts)");
        }
        var at = signed ? 2 : 1;
        try {
            Signature signature = null;
            if (signed) {
                DECODER.decode(parts[7]); // well-formed Base64url
                signature = new Signature(parts[1], parts[7]);
            }
            return new ActivityToken(WorkflowName.of(decode(parts[at])), WorkflowId.of(decode(parts[at + 1])), Integer.parseInt(parts[at + 2]),
                                     StepId.of(decode(parts[at + 3])), Integer.parseInt(parts[at + 4]), signature);
        } catch (RuntimeException e) {
            // Neither e nor its message: both can repeat a part of the token
            throw new IllegalArgumentException("Not an activity token (" + parts.length + " parts, at least one malformed)");
        }
    }

    /**
     * @return the URL-safe string form that {@link #parse(String)} reads: {@code wt2.<keyId>.<fields>.<mac>} when
     * signed, {@code wt1.<fields>} otherwise
     */
    @Override
    public String toString() {
        return signature == null ? UNSIGNED_PREFIX + "." + fields() : signedContent(signature.keyId()) + "." + signature.mac();
    }

    /**
     * @return what the MAC is computed over: {@code wt2.<keyId>.<fields>}
     */
    String signedContent(String keyId) {
        return SIGNED_PREFIX + "." + keyId + "." + fields();
    }

    private String fields() {
        return encode(workflowType.toString()) + "." + encode(workflowId.toString()) + "." + generation + "." + encode(stepId.toString()) + "." + attempt;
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
