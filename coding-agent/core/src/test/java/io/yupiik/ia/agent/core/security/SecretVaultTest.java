/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class SecretVaultTest {
    @Test
    void identitiesAreIsolatedIncludingMissingIdentity() {
        final var vault = new SecretVault();
        vault.record("a", "fake", "secret-a");
        vault.record("b", "fake", "secret-b");
        for (final var identity : new String[] {null, "", " "}) {
            vault.record(identity, "anonymous-fake", "anonymous-secret");
            assertNull(vault.realOf(identity, "fake"));
            assertNull(vault.fakeOf(identity, "anonymous-secret"));
            assertEquals(0, vault.count(identity));
            vault.clear(identity);
        }
        assertEquals("secret-a", vault.realOf("a", "fake"));
        assertEquals("secret-b", vault.realOf("b", "fake"));
        vault.clear("a");
        assertNull(vault.realOf("a", "fake"));
        assertEquals("secret-b", vault.realOf("b", "fake"));
    }

    @Test
    void concurrentReadsSnapshotsWritesAndClearsRemainBounded() throws Exception {
        final var vault = new SecretVault();
        final var start = new CountDownLatch(1);
        final var tasks = new ArrayList<Future<?>>();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int worker = 0; worker < 8; worker++) {
                final var id = worker;
                tasks.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 2_000; i++) {
                        final var suffix = id + "-" + i;
                        vault.record("shared", "fake-" + suffix, "real-" + suffix);
                        vault.realOf("shared", "fake-" + suffix);
                        vault.fakeOf("shared", "real-" + suffix);
                        if (i % 200 == 0) {
                            vault.forEachFake(
                                    "shared", (fake, real) -> assertEquals(fake.substring(5), real.substring(5)));
                            assertTrue(vault.count("shared") <= SecretVault.MAX_ENTRIES_PER_SESSION);
                        }
                        if (id == 0 && i % 500 == 0) {
                            vault.clear("shared");
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (final var task : tasks) {
                task.get();
            }
        }
        assertTrue(vault.count("shared") <= SecretVault.MAX_ENTRIES_PER_SESSION);
        vault.clear("shared");
        assertEquals(0, vault.count("shared"));
    }

    @Test
    void evictionBoundsBothDirectionsAndUsesInsertionOrder() {
        final var vault = new SecretVault();
        for (int i = 0; i <= SecretVault.MAX_ENTRIES_PER_SESSION; i++) {
            vault.record("s", "fake-" + i, "real-" + i);
            vault.realOf("s", "fake-0");
        }
        assertEquals(SecretVault.MAX_ENTRIES_PER_SESSION, vault.count("s"));
        assertNull(vault.realOf("s", "fake-0"));
        assertNull(vault.fakeOf("s", "real-0"));
        assertEquals("fake-1", vault.fakeOf("s", "real-1"));
    }
}
