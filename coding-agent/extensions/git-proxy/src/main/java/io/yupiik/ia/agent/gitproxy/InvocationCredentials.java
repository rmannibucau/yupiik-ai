/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 */
package io.yupiik.ia.agent.gitproxy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * One invocation's local Git password, never an upstream credential. This object starts no listener.
 * The host must privately hand off the password, bind this instance to one session/run/generation,
 * and provide a fail-closed authority check including expiry, policy and credential revocation.
 * A username is only a lookup hint. Every continuation needs a newly constructed instance.
 *
 * <p>Authentication is not repository/ref authorization: the host must still resolve an opaque
 * alias to an exact approved snapshot at dispatch and recheck authority during streaming.
 * Use only on an existing trusted bridge/TLS listener, or explicitly trusted same-user loopback;
 * Basic authentication does not encrypt the password. Closing fences admission, not remote effects
 * or resource drainage. The owner must separately cancel and drain its exchanges/store.
 */
public final class InvocationCredentials implements AutoCloseable {
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    private static final Pattern PASSWORD = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final String username;
    private final byte[] verifier;
    private final Runnable authority;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Only the verifier is retained; the callback must use a private, non-logging handoff. */
    public InvocationCredentials(
            final String username, final Runnable authority, final Consumer<String> privateHandoff) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new IllegalArgumentException("Invalid invocation handle");
        }
        this.username = username;
        this.authority = Objects.requireNonNull(authority);
        Objects.requireNonNull(privateHandoff);
        check();
        final var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        final var password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        verifier = hash(password);
        privateHandoff.accept(password);
    }

    /** Check current host authority at dispatch and while streaming, not just at login. */
    public void check() {
        if (closed.get()) {
            throw new IllegalStateException("Git invocation unavailable");
        }
        try {
            authority.run();
        } catch (final RuntimeException unavailable) {
            close();
            throw new IllegalStateException("Git invocation unavailable");
        }
        if (closed.get()) {
            throw new IllegalStateException("Git invocation unavailable");
        }
    }

    /** Wrong credentials never invoke the host or read request content. */
    public boolean authenticate(final String authorization) {
        if (closed.get()
                || authorization == null
                || authorization.length() > 256
                || !authorization.startsWith("Basic ")) {
            return false;
        }
        final String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(authorization.substring(6)), StandardCharsets.US_ASCII);
        } catch (final IllegalArgumentException malformed) {
            return false;
        }
        final var prefix = username + ":";
        if (!decoded.startsWith(prefix)) {
            return false;
        }
        final var password = decoded.substring(prefix.length());
        if (!PASSWORD.matcher(password).matches() || !MessageDigest.isEqual(verifier, hash(password))) {
            return false;
        }
        try {
            check();
            return true;
        } catch (final IllegalStateException unavailable) {
            return false;
        }
    }

    @Override
    public void close() {
        closed.set(true);
    }

    private static byte[] hash(final String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
