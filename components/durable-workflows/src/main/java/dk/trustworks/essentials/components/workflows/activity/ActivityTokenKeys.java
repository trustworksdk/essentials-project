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

import java.util.*;
import java.util.regex.Pattern;

import static dk.trustworks.essentials.shared.FailFast.requireNonNull;

/**
 * The HMAC keys activity tokens are signed and verified with (decision G111): one current key, which signs every new
 * token, and any number of previous keys, which still verify tokens signed before a rotation. Each key has a short id
 * that the signed token carries, so verification picks the key without trying them all.
 * <p>
 * Rotation: add a new key as current and move the old current key to {@code previous}; once every token signed with
 * it has been answered or has expired, drop it. A token signed with a dropped key is refused.
 * <p>
 * Key material never appears in {@link #toString()}, in an exception message or in a log line.
 */
public final class ActivityTokenKeys {
    /** The least secret length, in bytes: the output size of HMAC-SHA256 */
    public static final int MIN_SECRET_BYTES = 32;

    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private final Key              current;
    private final Map<String, Key> byId;

    private ActivityTokenKeys(Key current, List<Key> previous) {
        this.current = requireNonNull(current, "No current key provided");
        requireNonNull(previous, "No previous keys provided");
        var keys = new LinkedHashMap<String, Key>();
        keys.put(current.keyId(), current);
        for (var key : previous) {
            requireNonNull(key, "A previous key is null");
            if (keys.putIfAbsent(key.keyId(), key) != null) {
                throw new IllegalArgumentException("Key id '" + key.keyId() + "' is used by more than one activity token key");
            }
        }
        this.byId = Collections.unmodifiableMap(keys);
    }

    /**
     * @param current the key every new token is signed with
     */
    public static ActivityTokenKeys of(Key current) {
        return new ActivityTokenKeys(current, List.of());
    }

    /**
     * @param current  the key every new token is signed with
     * @param previous keys that still verify tokens signed before a rotation; their ids must differ from each other and
     *                 from {@code current}'s
     */
    public static ActivityTokenKeys of(Key current, Key... previous) {
        return new ActivityTokenKeys(current, List.of(requireNonNull(previous, "No previous keys provided")));
    }

    /**
     * @param current  the key every new token is signed with
     * @param previous keys that still verify tokens signed before a rotation
     */
    public static ActivityTokenKeys of(Key current, List<Key> previous) {
        return new ActivityTokenKeys(current, previous);
    }

    /**
     * @return the key new tokens are signed with
     */
    public Key current() {
        return current;
    }

    /**
     * @return the key with this id, the current or a previous one
     */
    public Optional<Key> key(String keyId) {
        return Optional.ofNullable(byId.get(keyId));
    }

    /**
     * @return the ids of every key, the current one first
     */
    public List<String> keyIds() {
        return List.copyOf(byId.keySet());
    }

    @Override
    public String toString() {
        return "ActivityTokenKeys{current=" + current.keyId() + ", all=" + byId.keySet() + "}";
    }

    /**
     * One HMAC-SHA256 key and its id.
     */
    public static final class Key {
        private final String keyId;
        private final byte[] secret;

        private Key(String keyId, byte[] secret) {
            requireNonNull(keyId, "No keyId provided");
            requireNonNull(secret, "No secret provided");
            if (!KEY_ID.matcher(keyId).matches()) {
                throw new IllegalArgumentException("An activity token key id is 1 to 32 characters of A-Z, a-z, 0-9, '_' and '-', was '" + keyId + "'");
            }
            if (secret.length < MIN_SECRET_BYTES) {
                throw new IllegalArgumentException("The secret of activity token key '" + keyId + "' is " + secret.length + " bytes; at least " +
                                                   MIN_SECRET_BYTES + " are needed");
            }
            this.keyId = keyId;
            this.secret = secret.clone();
        }

        /**
         * @param keyId  a short id, 1 to 32 characters of {@code A-Z a-z 0-9 _ -}, carried in every token this key signs
         * @param secret at least {@value #MIN_SECRET_BYTES} random bytes; copied
         */
        public static Key of(String keyId, byte[] secret) {
            return new Key(keyId, secret);
        }

        /**
         * @param keyId        a short id, carried in every token this key signs
         * @param base64Secret the secret in standard or URL-safe Base64, at least {@value #MIN_SECRET_BYTES} bytes decoded;
         *                     what a property or a secret store usually holds
         */
        public static Key ofBase64(String keyId, String base64Secret) {
            requireNonNull(base64Secret, "No secret provided");
            byte[] secret;
            try {
                secret = base64Secret.indexOf('-') >= 0 || base64Secret.indexOf('_') >= 0
                         ? Base64.getUrlDecoder().decode(base64Secret.trim())
                         : Base64.getDecoder().decode(base64Secret.trim());
            } catch (IllegalArgumentException e) {
                // the message of the decoder could quote part of the secret
                throw new IllegalArgumentException("The secret of activity token key '" + keyId + "' is not valid Base64");
            }
            return new Key(keyId, secret);
        }

        public String keyId() {
            return keyId;
        }

        /** The secret, for {@link ActivityTokenSigner} only */
        byte[] secret() {
            return secret;
        }

        /**
         * @return the key id only, never the secret
         */
        @Override
        public String toString() {
            return "Key{" + keyId + "}";
        }
    }
}
