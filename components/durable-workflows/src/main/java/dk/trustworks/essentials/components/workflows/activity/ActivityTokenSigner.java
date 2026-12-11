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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Base64;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * Signs and verifies {@link ActivityToken}s with HMAC-SHA256 (decisions G111-G113).
 * <ul>
 *     <li>{@link #none()}: no keys. {@link #sign} returns the token unchanged (an unsigned {@code wt1} token) and
 *     {@link #verify} accepts every token, so behaviour is as before signing existed.</li>
 *     <li>{@link #of(ActivityTokenKeys)}: {@link #sign} signs with the current key; {@link #verify} accepts only a
 *     signed token whose MAC verifies under the key its key id names, the current or a previous one.</li>
 *     <li>{@link #of(ActivityTokenKeys, boolean) of(keys, true)}: mixed mode, for rolling signing out while unsigned
 *     tokens are still in flight. New tokens are signed; an unsigned token is accepted, a signed one must verify.</li>
 * </ul>
 * A refused token is an {@link IllegalArgumentException} whose message says only that the token was refused: not
 * whether the key id was unknown, the MAC wrong or the token unsigned. MACs are compared in constant time
 * ({@link MessageDigest#isEqual}). Thread-safe.
 */
public final class ActivityTokenSigner {
    /** The message of every refusal; deliberately the same for every reason */
    public static final String REFUSED = "The activity token was refused";

    private static final String         ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder ENCODER   = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER   = Base64.getUrlDecoder();
    private static final ActivityTokenSigner NONE = new ActivityTokenSigner(null, true);

    private final ActivityTokenKeys keys;
    private final boolean           acceptUnsigned;

    private ActivityTokenSigner(ActivityTokenKeys keys, boolean acceptUnsigned) {
        this.keys = keys;
        this.acceptUnsigned = acceptUnsigned;
    }

    /**
     * @return a signer without keys: tokens stay unsigned and every token is accepted
     */
    public static ActivityTokenSigner none() {
        return NONE;
    }

    /**
     * @return a signer that signs with {@code keys}' current key and accepts only tokens that verify
     */
    public static ActivityTokenSigner of(ActivityTokenKeys keys) {
        return of(keys, false);
    }

    /**
     * @param keys           the keys
     * @param acceptUnsigned true to also accept unsigned ({@code wt1}) tokens: mixed mode while signing is rolled out
     */
    public static ActivityTokenSigner of(ActivityTokenKeys keys, boolean acceptUnsigned) {
        return new ActivityTokenSigner(requireNonNull(keys, "No keys provided"), acceptUnsigned);
    }

    /**
     * @return true when this signer has keys and signs new tokens
     */
    public boolean signs() {
        return keys != null;
    }

    /**
     * @return {@code token} signed with the current key; {@code token} itself when this signer has no keys
     */
    public ActivityToken sign(ActivityToken token) {
        requireNonNull(token, "No token provided");
        if (keys == null) {
            return token;
        }
        var key = keys.current();
        var unsigned = token.unsigned();
        var mac = ENCODER.encodeToString(mac(key, unsigned.signedContent(key.keyId())));
        return new ActivityToken(unsigned.workflowType(), unsigned.workflowId(), unsigned.generation(), unsigned.stepId(), unsigned.attempt(),
                                 new ActivityToken.Signature(key.keyId(), mac));
    }

    /**
     * @return true when {@link #verify} accepts {@code token}
     */
    public boolean verifies(ActivityToken token) {
        requireNonNull(token, "No token provided");
        if (keys == null) {
            return true;
        }
        var signature = token.signature();
        if (signature == null) {
            return acceptUnsigned;
        }
        var key = keys.key(signature.keyId());
        // an unknown key id costs a MAC too, so it cannot be told from a wrong MAC by timing
        var expected = mac(key.orElse(keys.current()), token.signedContent(signature.keyId()));
        byte[] given;
        try {
            given = DECODER.decode(signature.mac());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, given) & key.isPresent();
    }

    /**
     * @throws IllegalArgumentException with the message {@value #REFUSED} when {@code token} is not accepted
     */
    public void verify(ActivityToken token) {
        if (!verifies(token)) {
            throw new IllegalArgumentException(REFUSED);
        }
    }

    private static byte[] mac(ActivityTokenKeys.Key key, String content) {
        try {
            var mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key.secret(), ALGORITHM));
            return mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            // HmacSHA256 is required of every Java platform; never name the key material
            throw new IllegalStateException("Cannot compute " + ALGORITHM + " for activity token key '" + key.keyId() + "'", e);
        }
    }

    @Override
    public String toString() {
        return keys == null ? "ActivityTokenSigner{none}" : "ActivityTokenSigner{" + keys + ", acceptUnsigned=" + acceptUnsigned + "}";
    }
}
