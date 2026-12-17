/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.security;

import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.security.LinuxLibSecret.Function;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LinuxLibSecretTest {
    @Test
    void distinguishesLibraryAbsenceFromAnUnusableLibrary() {
        assertInstanceOf(
                OsSensitiveDataVault.LibraryUnavailable.class,
                LinuxLibSecret.loadFailure(
                        "libsecret-1.so.0: cannot open shared object file: No such file or directory"));
        assertInstanceOf(
                OsSensitiveDataVault.LibraryUnavailable.class,
                LinuxLibSecret.loadFailure("Error loading shared library libsecret-1.so.0: No such file or directory"));
        for (final var detail : List.of(
                "libglib-2.0.so.0: cannot open shared object file: No such file or directory",
                "libsecret-1.so.0: wrong ELF class: ELFCLASS32",
                "libsecret-1.so.0: cannot open shared object file: Permission denied",
                "")) {
            assertEquals(IOException.class, LinuxLibSecret.loadFailure(detail).getClass());
        }
    }

    @Test
    void readsBinaryAndDistinguishesEmptyMissingAndFailedSearch() throws IOException {
        try (final var mock = new Mock()) {
            assertArrayEquals(mock.payload, mock.vault.read("profile", "key"));
            assertEquals(Map.of("yupiik-vault-namespace", "profile", "yupiik-vault-key", "key"), mock.attributes);
            assertTrue(mock.calls.contains(Function.secret_value_unref));
            assertTrue(mock.calls.contains(Function.g_list_free_full));
            mock.payload = new byte[0];
            assertArrayEquals(new byte[0], mock.vault.read("profile", "key"));
            mock.missing = true;
            assertNull(mock.vault.read("profile", "key"));
            assertFalse(mock.vault.delete("profile", "key"));
            mock.searchError = true;
            assertThrows(IOException.class, () -> mock.vault.read("profile", "key"));
            assertTrue(mock.calls.contains(Function.g_error_free));
            assertFalse(mock.calls.contains(Function.secret_service_unlock_sync));
        }
    }

    @Test
    void onlyExplicitUnlockCallsThePromptCapableLibsecretOperation() throws IOException {
        try (final var mock = new Mock()) {
            mock.collectionLocked = true;
            assertThrows(IOException.class, () -> mock.vault.read("profile", "key"));
            assertThrows(IOException.class, () -> mock.vault.write("profile", "key", mock.payload, null));
            assertThrows(IOException.class, () -> mock.vault.delete("profile", "key"));
            assertFalse(mock.calls.contains(Function.secret_collection_search_sync));
            assertFalse(mock.calls.contains(Function.secret_service_unlock_sync));
            mock.unlockCount = 0;
            assertThrows(IOException.class, mock.vault::unlock);
            mock.unlockCount = 1;
            mock.vault.unlock();
            assertTrue(mock.calls.contains(Function.g_list_free));
            mock.itemLocked = true;
            assertThrows(IOException.class, () -> mock.vault.read("profile", "key"));
            assertThrows(IOException.class, () -> mock.vault.delete("profile", "key"));
            assertFalse(mock.calls.contains(Function.secret_item_load_secret_sync));
            assertFalse(mock.calls.contains(Function.g_dbus_proxy_call_sync));
        }
    }

    @Test
    void mutatorsRejectServerPromptsWithoutRunningThem() throws IOException {
        try (final var mock = new Mock()) {
            mock.prompt = "/prompt/1";
            assertThrows(IOException.class, () -> mock.vault.write("profile", "key", mock.payload, null));
            assertThrows(IOException.class, () -> mock.vault.delete("profile", "key"));
            mock.prompt = "/";
            mock.vault.write("profile", "key", mock.payload, null);
            mock.payload = new byte[0];
            mock.vault.write("profile", "key", mock.payload, null);
            assertTrue(mock.vault.delete("profile", "key"));
            assertFalse(mock.calls.contains(Function.secret_service_unlock_sync));
        }
    }

    @Test
    void showsScopedLabelsWithoutChangingLookupAttributes() throws IOException {
        final var mcpFilename = "a".repeat(64) + ".json";
        final var labels = Map.of(
                "provider-secrets/openai-key",
                "Yupiik Coding Agent - provider - openai-key",
                "providers/work/codex.auth.json",
                "Yupiik Coding Agent - provider - work/codex.auth.json",
                "mcp-oauth/" + mcpFilename,
                "Yupiik Coding Agent - mcp - " + mcpFilename,
                "my-key",
                "Yupiik Coding Agent - custom - my-key");
        for (final var entry : labels.entrySet()) {
            try (final var mock = new Mock()) {
                mock.expectedKey = entry.getKey();
                mock.expectedLabel = entry.getValue();
                mock.vault.write("profile", entry.getKey(), mock.payload, null);
                assertArrayEquals(mock.payload, mock.vault.read("profile", entry.getKey()));
                assertEquals(
                        Map.of("yupiik-vault-namespace", "profile", "yupiik-vault-key", entry.getKey()),
                        mock.attributes);
            }
        }
    }

    @Test
    void showsMcpServerNameButStillUsesTheHashedKeyForWriteReadAndDelete() throws IOException {
        try (final var mock = new Mock()) {
            final var key = "mcp-oauth/" + "a".repeat(64) + ".json";
            final var attributes = Map.of("yupiik-vault-namespace", "profile", "yupiik-vault-key", key);
            mock.expectedKey = key;
            mock.expectedLabel = "Yupiik Coding Agent - mcp - example.json";
            mock.vault.write("profile", key, mock.payload, "example");
            assertArrayEquals(mock.payload, mock.vault.read("profile", key));
            assertEquals(attributes, mock.attributes);
            mock.attributes.clear();
            assertTrue(mock.vault.delete("profile", key));
            assertEquals(attributes, mock.attributes);
        }
    }

    private static final class Mock implements LinuxLibSecret.Calls, AutoCloseable {
        private final Arena arena = Arena.ofConfined();
        private final MemorySegment opaque = arena.allocate(ADDRESS);
        private final MemorySegment list = arena.allocate(ADDRESS, 3);
        private final List<Function> calls = new ArrayList<>();
        private final Map<String, String> attributes = new HashMap<>();
        private final Map<Long, Object> variants = new HashMap<>();
        private final LinuxLibSecret vault = new LinuxLibSecret(JAVA_LONG, this);
        private byte[] payload = {0, 1, (byte) 0xff, 0};
        private MemorySegment writtenBuffer;
        private boolean missing;
        private boolean searchError;
        private boolean collectionLocked;
        private boolean itemLocked;
        private int unlockCount = 1;
        private String prompt = "/";
        private String expectedKey = "key";
        private String expectedLabel = "Yupiik Coding Agent - custom - key";

        private Mock() {
            list.setAtIndex(ADDRESS, 0, opaque);
        }

        @Override
        public Object invoke(final Function function, final Object... args) {
            calls.add(function);
            return switch (function) {
                case secret_service_get_sync,
                        secret_item_get_secret,
                        g_str_hash,
                        g_str_equal,
                        g_object_unref_address,
                        g_hash_table_new -> opaque;
                case secret_collection_for_alias_sync -> {
                    assertEquals("default", text(args[1]));
                    yield opaque;
                }
                case secret_collection_get_locked -> collectionLocked ? 1 : 0;
                case secret_item_get_locked -> itemLocked ? 1 : 0;
                case g_hash_table_insert -> {
                    attributes.put(text(args[1]), text(args[2]));
                    yield 1;
                }
                case secret_collection_search_sync -> {
                    assertEquals(2, args[3]); // ALL, without UNLOCK or LOAD_SECRETS.
                    assertEquals(NULL, args[4]);
                    if (searchError) {
                        ((MemorySegment) args[5]).set(ADDRESS, 0, opaque);
                        yield NULL;
                    }
                    yield missing ? NULL : list;
                }
                case secret_item_load_secret_sync, secret_service_ensure_session_sync -> 1;
                case secret_value_get -> {
                    ((MemorySegment) args[1]).set(JAVA_LONG, 0, payload.length);
                    yield payload.length == 0 ? NULL : arena.allocateFrom(JAVA_BYTE, payload);
                }
                case secret_value_new -> {
                    writtenBuffer = (MemorySegment) args[0];
                    assertEquals((long) payload.length, args[1]);
                    assertEquals("application/octet-stream", text(args[2]));
                    assertArrayEquals(
                            payload, writtenBuffer.asSlice(0, payload.length).toArray(JAVA_BYTE));
                    yield opaque;
                }
                case secret_service_encode_dbus_secret -> {
                    assertArrayEquals(new byte[Math.max(1, payload.length)], writtenBuffer.toArray(JAVA_BYTE));
                    yield variant("encoded");
                }
                case g_variant_new_string -> variant(text(args[0]));
                case g_variant_new_boolean -> variant(args[0]);
                case g_variant_new_variant -> variant(value(args[0]));
                case g_variant_new_dict_entry -> variant(List.of(value(args[0]), value(args[1])));
                case g_variant_new_array -> variant(children(args[1], args[2]));
                case g_variant_new_tuple -> variant(children(args[0], args[1]));
                case g_dbus_proxy_call_sync -> {
                    assertEquals(0, args[3]); // No interactive authorization flag.
                    final var method = text(args[1]);
                    if ("CreateItem".equals(method)) {
                        assertEquals(
                                List.of(
                                        List.of(
                                                List.of("org.freedesktop.Secret.Item.Label", expectedLabel),
                                                List.of(
                                                        "org.freedesktop.Secret.Item.Attributes",
                                                        List.of(
                                                                List.of("yupiik-vault-namespace", "profile"),
                                                                List.of("yupiik-vault-key", expectedKey)))),
                                        "encoded",
                                        1),
                                value(args[2]));
                        yield variant(List.of("/item/1", prompt));
                    }
                    assertEquals("Delete", method);
                    assertEquals(NULL, args[2]);
                    yield variant(List.of(prompt));
                }
                case g_variant_is_of_type ->
                    ((List<?>) value(args[0])).size() == text(args[1]).length() - 2 ? 1 : 0;
                case g_variant_get_child_value ->
                    variant(((List<?>) value(args[0])).get(((Number) args[1]).intValue()));
                case g_variant_get_string -> {
                    final var path = (String) value(args[0]);
                    ((MemorySegment) args[1]).set(JAVA_LONG, 0, path.length());
                    yield arena.allocateFrom(path);
                }
                case g_list_prepend -> list;
                case secret_service_unlock_sync -> {
                    if (unlockCount > 0) {
                        collectionLocked = false;
                    }
                    yield unlockCount;
                }
                case g_error_free,
                        g_list_free,
                        g_list_free_full,
                        g_object_unref,
                        g_hash_table_unref,
                        g_variant_unref,
                        secret_value_unref -> null;
            };
        }

        private MemorySegment variant(final Object value) {
            final var pointer = arena.allocate(ADDRESS);
            variants.put(pointer.address(), value);
            return pointer;
        }

        private Object value(final Object pointer) {
            return variants.get(((MemorySegment) pointer).address());
        }

        private List<Object> children(final Object pointers, final Object count) {
            final var children = new ArrayList<>();
            for (int i = 0; i < ((Number) count).intValue(); i++) {
                children.add(value(((MemorySegment) pointers).getAtIndex(ADDRESS, i)));
            }
            return children;
        }

        private static String text(final Object arg) {
            return ((MemorySegment) arg).getString(0);
        }

        @Override
        public void close() {
            arena.close();
        }
    }
}
