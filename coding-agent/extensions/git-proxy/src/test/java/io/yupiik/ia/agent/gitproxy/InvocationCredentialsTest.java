/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.gitproxy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class InvocationCredentialsTest {
    @Test
    void onlyMatchingPasswordAndHandleReachCurrentAuthority() {
        final var checks = new AtomicInteger();
        final var password = new AtomicReference<String>();
        try (final var credentials =
                new InvocationCredentials("attempt-1", checks::incrementAndGet, value -> password.set(value))) {
            final var initial = checks.get();
            for (final var wrong : new String[] {
                null,
                "Basic !",
                "Bearer " + password.get(),
                basic("attempt-1", "x".repeat(43)),
                basic("attempt-2", password.get()),
                basic("attempt-1", password.get() + ":other")
            }) {
                assertFalse(credentials.authenticate(wrong));
            }
            assertEquals(initial, checks.get());
            assertTrue(credentials.authenticate(basic("attempt-1", password.get())));
            assertEquals(initial + 1, checks.get());
            assertFalse(credentials.toString().contains(password.get()));
        }
    }

    @Test
    void continuationIsFreshEvenWithSameLookupHandleAndClosedScopeCannotReopen() {
        final var oldPassword = new AtomicReference<String>();
        final var newPassword = new AtomicReference<String>();
        final var old = new InvocationCredentials("attempt", () -> {}, value -> oldPassword.set(value));
        old.close();
        old.close();
        try (final var fresh = new InvocationCredentials("attempt", () -> {}, value -> newPassword.set(value))) {
            assertNotEquals(oldPassword.get(), newPassword.get());
            assertFalse(old.authenticate(basic("attempt", oldPassword.get())));
            assertThrows(IllegalStateException.class, old::check);
            assertFalse(fresh.authenticate(basic("attempt", oldPassword.get())));
            assertTrue(fresh.authenticate(basic("attempt", newPassword.get())));
        }
    }

    @Test
    void hostExpiryAndRevocationPermanentlyFenceAdmissionWithoutWallClockWaits() {
        final var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final var expiry = now.get().plusSeconds(30);
        final var allowed = new AtomicBoolean(true);
        final var password = new AtomicReference<String>();
        try (final var credentials = new InvocationCredentials(
                "attempt",
                () -> {
                    if (!allowed.get() || !now.get().isBefore(expiry)) {
                        throw new IllegalStateException("sensitive authority diagnostic");
                    }
                },
                value -> password.set(value))) {
            assertTrue(credentials.authenticate(basic("attempt", password.get())));
            now.set(expiry);
            assertFalse(credentials.authenticate(basic("attempt", password.get())));
            now.set(expiry.minusSeconds(1));
            assertFalse(credentials.authenticate(basic("attempt", password.get())));
        }
        try (final var credentials = new InvocationCredentials(
                "attempt",
                () -> {
                    if (!allowed.get()) {
                        throw new IllegalStateException("sensitive authority diagnostic");
                    }
                },
                value -> password.set(value))) {
            allowed.set(false);
            final var failure = assertThrows(IllegalStateException.class, () -> credentials.check());
            assertFalse(failure.toString().contains("sensitive"));
            assertNull(failure.getCause());
            allowed.set(true);
            assertFalse(credentials.authenticate(basic("attempt", password.get())));
        }
    }

    @Test
    void hostWaitingStateFencesInvocationAndResumeRequiresFreshCredentials() {
        final var state = new AtomicReference<>("RUNNING");
        final Runnable authority = () -> {
            if (!"RUNNING".equals(state.get())) {
                throw new IllegalStateException("Task is not dispatchable");
            }
        };
        final var oldPassword = new AtomicReference<String>();
        final var freshPassword = new AtomicReference<String>();
        try (final var old = new InvocationCredentials("task-attempt", authority, value -> oldPassword.set(value))) {
            assertTrue(old.authenticate(basic("task-attempt", oldPassword.get())));
            state.set("WAITING");
            assertFalse(old.authenticate(basic("task-attempt", oldPassword.get())));
            assertThrows(
                    IllegalStateException.class,
                    () -> new InvocationCredentials("task-attempt", authority, value -> freshPassword.set(value)));
            assertNull(freshPassword.get());
            state.set("RUNNING");
            assertFalse(old.authenticate(basic("task-attempt", oldPassword.get())));
            try (final var resumed =
                    new InvocationCredentials("task-attempt", authority, value -> freshPassword.set(value))) {
                assertNotEquals(oldPassword.get(), freshPassword.get());
                assertFalse(resumed.authenticate(basic("task-attempt", oldPassword.get())));
                assertTrue(resumed.authenticate(basic("task-attempt", freshPassword.get())));
            }
        }
    }

    @Test
    void authorityUnavailableAtCreationNeverHandsOffAPassword() {
        final var password = new AtomicReference<String>();
        assertThrows(
                IllegalStateException.class,
                () -> new InvocationCredentials(
                        "attempt",
                        () -> {
                            throw new IllegalStateException("denied");
                        },
                        value -> password.set(value)));
        assertNull(password.get());
    }

    private static String basic(final String username, final String password) {
        return "Basic "
                + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.US_ASCII));
    }
}
