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
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.*;

/**
 * Decisions G111-G113: HMAC-signed activity tokens, key rotation and mixed mode.
 */
class ActivityTokenSignerTest {
    static final ActivityTokenKeys.Key K1 = key("k1", 1);
    static final ActivityTokenKeys.Key K2 = key("k2", 2);
    static final ActivityToken         TOKEN = new ActivityToken(WorkflowName.of("Payments"), WorkflowId.of("order-1"), 2, StepId.of("charge"), 3);

    static ActivityTokenKeys.Key key(String id, int seed) {
        var secret = new byte[32];
        Arrays.fill(secret, (byte) seed);
        return ActivityTokenKeys.Key.of(id, secret);
    }

    @Test
    void a_signed_token_round_trips_through_its_string_form_and_verifies() {
        var signer = ActivityTokenSigner.of(ActivityTokenKeys.of(K1));
        var signed = signer.sign(TOKEN);

        assertThat(signed.isSigned()).isTrue();
        assertThat(signed.signature().keyId()).isEqualTo("k1");
        var text = signed.toString();
        assertThat(text).startsWith("wt2.k1.").matches("[A-Za-z0-9_.-]+").doesNotContain("=");
        assertThat(text.split("\\.")).hasSize(8);
        var parsed = ActivityToken.parse(text);
        assertThat(parsed).isEqualTo(signed);
        assertThat(parsed.unsigned()).isEqualTo(TOKEN);
        assertThat(parsed).isNotEqualTo(TOKEN);
        assertThatCode(() -> signer.verify(parsed)).doesNotThrowAnyException();
        // signing twice is stable, and signing a signed token re-signs its fields
        assertThat(signer.sign(signed)).isEqualTo(signed);
    }

    @Test
    void tampering_with_any_part_of_a_signed_token_is_refused() {
        var signer = ActivityTokenSigner.of(ActivityTokenKeys.of(K1, K2));
        var parts = signer.sign(TOKEN).toString().split("\\.");
        var other = new ActivityToken(WorkflowName.of("Payments2"), WorkflowId.of("order-2"), 5, StepId.of("refund"), 9).toString().split("\\.");
        // other's fields are at 1..5 of its wt1 form; the signed form has them at 2..6
        var replacements = new HashMap<Integer, String>();
        replacements.put(1, "k2");           // another known key id
        replacements.put(2, other[1]);       // type
        replacements.put(3, other[2]);       // workflow id
        replacements.put(4, other[3]);       // generation
        replacements.put(5, other[4]);       // step id
        replacements.put(6, other[5]);       // attempt
        var mac = parts[7];
        replacements.put(7, (mac.charAt(0) == 'A' ? "B" : "A") + mac.substring(1));
        replacements.forEach((index, value) -> {
            var tampered = parts.clone();
            tampered[index] = value;
            var token = ActivityToken.parse(String.join(".", tampered));
            assertThatThrownBy(() -> signer.verify(token)).as("part " + index)
                                                          .isInstanceOf(IllegalArgumentException.class)
                                                          .hasMessage(ActivityTokenSigner.REFUSED);
        });
    }

    @Test
    void a_token_signed_with_another_key_or_an_unknown_key_id_is_refused() {
        var signedByK2 = ActivityTokenSigner.of(ActivityTokenKeys.of(K2)).sign(TOKEN);
        var verifier = ActivityTokenSigner.of(ActivityTokenKeys.of(K1));
        assertThatThrownBy(() -> verifier.verify(signedByK2)).isInstanceOf(IllegalArgumentException.class).hasMessage(ActivityTokenSigner.REFUSED);

        // the same key id with another secret
        var impostor = ActivityTokenSigner.of(ActivityTokenKeys.of(key("k1", 7))).sign(TOKEN);
        assertThatThrownBy(() -> verifier.verify(impostor)).isInstanceOf(IllegalArgumentException.class).hasMessage(ActivityTokenSigner.REFUSED);
    }

    @Test
    void after_a_rotation_a_previous_key_still_verifies_and_a_removed_key_does_not() {
        var signedByK1 = ActivityTokenSigner.of(ActivityTokenKeys.of(K1)).sign(TOKEN);

        var rotated = ActivityTokenSigner.of(ActivityTokenKeys.of(K2, K1));
        assertThatCode(() -> rotated.verify(signedByK1)).doesNotThrowAnyException();
        assertThat(rotated.sign(TOKEN).signature().keyId()).isEqualTo("k2");

        var k1Removed = ActivityTokenSigner.of(ActivityTokenKeys.of(K2));
        assertThatThrownBy(() -> k1Removed.verify(signedByK1)).isInstanceOf(IllegalArgumentException.class).hasMessage(ActivityTokenSigner.REFUSED);
    }

    @Test
    void with_keys_an_unsigned_token_is_refused_unless_mixed_mode_is_on() {
        var strict = ActivityTokenSigner.of(ActivityTokenKeys.of(K1));
        assertThatThrownBy(() -> strict.verify(TOKEN)).isInstanceOf(IllegalArgumentException.class).hasMessage(ActivityTokenSigner.REFUSED);

        var mixed = ActivityTokenSigner.of(ActivityTokenKeys.of(K1), true);
        assertThatCode(() -> mixed.verify(TOKEN)).doesNotThrowAnyException();
        // mixed mode still signs new tokens and still checks a signed one
        assertThat(mixed.sign(TOKEN).isSigned()).isTrue();
        var badMac = ActivityToken.parse(ActivityTokenSigner.of(ActivityTokenKeys.of(K2)).sign(TOKEN).toString());
        assertThatThrownBy(() -> mixed.verify(badMac)).isInstanceOf(IllegalArgumentException.class).hasMessage(ActivityTokenSigner.REFUSED);
    }

    @Test
    void without_keys_tokens_stay_unsigned_and_every_token_is_accepted() {
        var none = ActivityTokenSigner.none();
        assertThat(none.signs()).isFalse();
        assertThat(none.sign(TOKEN)).isSameAs(TOKEN);
        assertThat(none.sign(TOKEN).toString()).startsWith("wt1.");
        assertThatCode(() -> none.verify(TOKEN)).doesNotThrowAnyException();
    }

    @Test
    void keys_are_validated_and_never_show_their_secret() {
        assertThatThrownBy(() -> ActivityTokenKeys.Key.of("k", new byte[31])).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("32");
        assertThatThrownBy(() -> ActivityTokenKeys.Key.of("k.1", new byte[32])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActivityTokenKeys.Key.of("", new byte[32])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ActivityTokenKeys.of(K1, key("k1", 9))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("k1");

        var secret = "c2VjcmV0LXNlY3JldC1zZWNyZXQtc2VjcmV0LXNlY3JldC0xMjM0NQ";
        var key = ActivityTokenKeys.Key.ofBase64("prod-2026", secret);
        var keys = ActivityTokenKeys.of(key, K1);
        assertThat(key.toString()).isEqualTo("Key{prod-2026}");
        assertThat(keys.toString()).doesNotContain(secret).contains("prod-2026");
        assertThat(ActivityTokenSigner.of(keys).toString()).doesNotContain(secret);
        assertThat(keys.keyIds()).containsExactly("prod-2026", "k1");
        assertThatThrownBy(() -> ActivityTokenKeys.Key.ofBase64("k", "not base64 !!" + secret)).isInstanceOf(IllegalArgumentException.class)
                                                                                         .message().doesNotContain(secret);
    }
}
