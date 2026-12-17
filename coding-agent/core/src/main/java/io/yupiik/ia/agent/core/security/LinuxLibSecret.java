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
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;

/** Synchronous libsecret/GLib boundary. Only secret_service_unlock_sync can run a prompt. */
@SuppressWarnings("restricted")
final class LinuxLibSecret {
    private static final String SONAME = "libsecret-1.so.0";
    private static final String ITEM_INTERFACE = "org.freedesktop.Secret.Item";
    private static final String NAMESPACE_ATTRIBUTE = "yupiik-vault-namespace";
    private static final String KEY_ATTRIBUTE = "yupiik-vault-key";
    private static final String LABEL_PREFIX = "Yupiik Coding Agent - ";
    private static final String PROVIDER_SECRET_PREFIX = ProviderSecretKey.DIRECTORY + '/';
    private static final String PROVIDER_PREFIX = "providers/";
    private static final String MCP_OAUTH_PREFIX = "mcp-oauth/";
    private static final int SEARCH_ALL = 1 << 1; // deliberately not SEARCH_UNLOCK or SEARCH_LOAD_SECRETS
    private static final long POINTER_BYTES = ADDRESS.byteSize();
    private static LinuxLibSecret loaded;

    private final ValueLayout size;
    private final Calls calls;

    LinuxLibSecret(final ValueLayout size, final Calls calls) {
        this.size = size;
        this.calls = calls;
    }

    static synchronized LinuxLibSecret load() throws IOException {
        if (loaded == null) {
            try {
                loaded = bind();
            } catch (final RuntimeException | LinkageError failure) {
                throw new IOException("Cannot initialize the Linux OS vault native binding", failure);
            }
        }
        return loaded;
    }

    private static LinuxLibSecret bind() throws IOException {
        final var linker = Linker.nativeLinker();
        final var defaults = linker.defaultLookup();
        final var loader = defaults.find("dlopen").isPresent()
                ? defaults
                : SymbolLookup.libraryLookup("libdl.so.2", Arena.global());
        final var open =
                linker.downcallHandle(loader.findOrThrow("dlopen"), FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT));
        final var error = linker.downcallHandle(loader.findOrThrow("dlerror"), FunctionDescriptor.of(ADDRESS));
        final var find =
                linker.downcallHandle(loader.findOrThrow("dlsym"), FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
        final var close =
                linker.downcallHandle(loader.findOrThrow("dlclose"), FunctionDescriptor.of(JAVA_INT, ADDRESS));
        final var size = (ValueLayout) linker.canonicalLayouts().get("size_t");
        try (final var arena = Arena.ofConfined()) {
            final var name = arena.allocateFrom(SONAME);
            // SymbolLookup.libraryLookup alone loses the distinction between absent and broken libraries.
            invoke(error);
            final var library = (MemorySegment) invoke(open, name, 2 /* RTLD_NOW */);
            if (isNull(library)) {
                final var detail = (MemorySegment) invoke(error);
                throw loadFailure(
                        isNull(detail) ? "" : detail.reinterpret(Long.MAX_VALUE).getString(0));
            }
            boolean bound = false;
            try {
                final var handles = new EnumMap<Function, MethodHandle>(Function.class);
                final var addresses = new EnumMap<Function, MemorySegment>(Function.class);
                for (final var function : Function.values()) {
                    final var nameToFind =
                            function == Function.g_object_unref_address ? "g_object_unref" : function.name();
                    final var symbol = (MemorySegment) invoke(find, library, arena.allocateFrom(nameToFind));
                    if (isNull(symbol)) {
                        throw new IOException("Missing Linux OS vault native symbol: " + nameToFind);
                    }
                    if (function.result == Kind.SYMBOL) {
                        addresses.put(function, symbol);
                    } else {
                        handles.put(function, linker.downcallHandle(symbol, function.descriptor(size)));
                    }
                }
                final var vault = new LinuxLibSecret(
                        size,
                        (function, arguments) -> function.result == Kind.SYMBOL
                                ? addresses.get(function)
                                : invoke(handles.get(function), arguments));
                bound = true; // Keep the handle loaded for the process; cached downcalls depend on it.
                return vault;
            } finally {
                if (!bound) {
                    invoke(close, library);
                }
            }
        }
    }

    static IOException loadFailure(final String detail) {
        if (detail.equals(SONAME + ": cannot open shared object file: No such file or directory")
                || detail.equals("Error loading shared library " + SONAME + ": No such file or directory")) {
            return new OsSensitiveDataVault.LibraryUnavailable();
        }
        return new IOException("Cannot load " + SONAME + " for the Linux OS vault");
    }

    byte[] read(final String namespace, final String key) throws IOException {
        try (final var scope = new Scope()) {
            final var collection = scope.openCollection();
            requireUnlocked(collection, Function.secret_collection_get_locked);
            final var items = scope.search(collection, namespace, key);
            if (isNull(items)) {
                return null;
            }
            if (!isNull(next(items))) {
                throw new IOException("Multiple items match the OS vault key");
            }
            final var item = data(items);
            requireUnlocked(item, Function.secret_item_get_locked);
            scope.checkResult(number(Function.secret_item_load_secret_sync, item, NULL, scope.error) != 0, "load item");
            final var value = scope.own(pointer(Function.secret_item_get_secret, item), Function.secret_value_unref);
            if (isNull(value)) {
                throw new IOException("Linux OS vault item has no loaded secret");
            }
            final var length = scope.arena.allocate(size);
            final var bytes = pointer(Function.secret_value_get, value, length);
            final var count = readSize(length);
            if (count < 0 || count > Integer.MAX_VALUE || (count != 0 && isNull(bytes))) {
                throw new IOException("Invalid Linux OS vault secret length");
            }
            return count == 0 ? new byte[0] : view(bytes, count).toArray(JAVA_BYTE);
        }
    }

    void write(final String namespace, final String key, final byte[] value, final String displayName)
            throws IOException {
        try (final var scope = new Scope()) {
            final var collection = scope.openCollection();
            requireUnlocked(collection, Function.secret_collection_get_locked);
            scope.checkResult(
                    number(Function.secret_service_ensure_session_sync, scope.service, NULL, scope.error) != 0,
                    "open session");
            final var input = scope.arena.allocate(Math.max(1, value.length));
            final MemorySegment secret;
            try {
                MemorySegment.copy(MemorySegment.ofArray(value), 0, input, 0, value.length);
                secret = scope.own(
                        pointer(
                                Function.secret_value_new,
                                input,
                                sizeArg(value.length),
                                scope.string("application/octet-stream")),
                        Function.secret_value_unref);
            } finally {
                input.fill((byte) 0);
            }
            if (isNull(secret)) {
                throw new IOException("Cannot allocate Linux OS vault secret");
            }

            final var encoded = pointer(Function.secret_service_encode_dbus_secret, scope.service, secret);
            if (isNull(encoded)) {
                throw new IOException("Cannot encode Linux OS vault secret");
            }
            final var attributes = scope.array(
                    scope.entry(NAMESPACE_ATTRIBUTE, scope.variantString(namespace)),
                    scope.entry(KEY_ATTRIBUTE, scope.variantString(key)));
            final var properties = scope.array(
                    scope.entry(
                            ITEM_INTERFACE + ".Label",
                            pointer(Function.g_variant_new_variant, scope.variantString(itemLabel(key, displayName)))),
                    scope.entry(ITEM_INTERFACE + ".Attributes", pointer(Function.g_variant_new_variant, attributes)));
            final var parameters = pointer(
                    Function.g_variant_new_tuple,
                    scope.pointers(properties, encoded, pointer(Function.g_variant_new_boolean, 1)),
                    sizeArg(3));

            // libsecret's create/store convenience functions may run a returned prompt. The raw
            // proxy call consumes the floating parameters and lets us reject a prompt instead.
            final var reply = scope.call(collection, "CreateItem", parameters, "(oo)");
            scope.rejectPrompt(reply, 1);
            if (scope.isRootPath(reply, 0)) {
                throw new IOException("Linux OS vault service did not create an item");
            }
        }
    }

    private static String itemLabel(final String key, final String displayName) {
        if (key.startsWith(PROVIDER_SECRET_PREFIX)) {
            return LABEL_PREFIX + "provider - " + key.substring(PROVIDER_SECRET_PREFIX.length());
        }
        if (key.startsWith(PROVIDER_PREFIX) && key.endsWith("/codex.auth.json")) {
            return LABEL_PREFIX + "provider - " + key.substring(PROVIDER_PREFIX.length());
        }
        if (key.startsWith(MCP_OAUTH_PREFIX)) {
            final var suffix = displayName == null
                            || displayName.isBlank()
                            || displayName.chars().anyMatch(Character::isISOControl)
                            || !StandardCharsets.UTF_8.newEncoder().canEncode(displayName)
                    ? key.substring(MCP_OAUTH_PREFIX.length())
                    : displayName + ".json";
            return LABEL_PREFIX + "mcp - " + suffix;
        }
        return LABEL_PREFIX + "custom - " + key;
    }

    boolean delete(final String namespace, final String key) throws IOException {
        try (final var scope = new Scope()) {
            final var collection = scope.openCollection();
            requireUnlocked(collection, Function.secret_collection_get_locked);
            final var items = scope.search(collection, namespace, key);
            for (var link = items; !isNull(link); link = next(link)) {
                requireUnlocked(data(link), Function.secret_item_get_locked);
            }
            // Like CreateItem, Delete can return a prompt even if the cached lock state was clear.
            for (var link = items; !isNull(link); link = next(link)) {
                scope.rejectPrompt(scope.call(data(link), "Delete", NULL, "(o)"), 0);
            }
            return !isNull(items);
        }
    }

    void unlock() throws IOException {
        try (final var scope = new Scope()) {
            final var collection = scope.openCollection();
            if (number(Function.secret_collection_get_locked, collection) != 0) {
                final var list = scope.own(pointer(Function.g_list_prepend, NULL, collection), Function.g_list_free);
                scope.checkResult(
                        number(Function.secret_service_unlock_sync, scope.service, list, NULL, NULL, scope.error) > 0,
                        "unlock default collection");
            }
        }
    }

    private void requireUnlocked(final MemorySegment object, final Function getLocked) throws IOException {
        if (number(getLocked, object) != 0) {
            throw new IOException("Linux OS vault is locked; unlock it explicitly before retrying");
        }
    }

    private Object sizeArg(final int value) {
        if (size instanceof ValueLayout.OfLong) {
            return (long) value;
        }
        return value;
    }

    private long readSize(final MemorySegment segment) {
        return size instanceof ValueLayout.OfLong wide
                ? segment.get(wide, 0)
                : Integer.toUnsignedLong(segment.get((ValueLayout.OfInt) size, 0));
    }

    private MemorySegment pointer(final Function function, final Object... args) {
        return (MemorySegment) calls.invoke(function, args);
    }

    private int number(final Function function, final Object... args) {
        return (int) calls.invoke(function, args);
    }

    private static MemorySegment data(final MemorySegment list) {
        return view(list, POINTER_BYTES).get(ADDRESS, 0);
    }

    private static MemorySegment next(final MemorySegment list) {
        return view(list, 2 * POINTER_BYTES).get(ADDRESS, POINTER_BYTES);
    }

    private static MemorySegment view(final MemorySegment pointer, final long size) {
        return pointer.byteSize() >= size ? pointer.asSlice(0, size) : pointer.reinterpret(size);
    }

    private static boolean isNull(final MemorySegment pointer) {
        return pointer.address() == 0;
    }

    private static Object invoke(final MethodHandle handle, final Object... arguments) {
        try {
            return handle.invokeWithArguments(arguments);
        } catch (final RuntimeException | Error failure) {
            throw failure;
        } catch (final Throwable failure) {
            throw new IllegalStateException("Linux OS vault downcall failed", failure);
        }
    }

    private final class Scope implements AutoCloseable {
        private final Arena arena = Arena.ofConfined();
        private final MemorySegment error = arena.allocate(ADDRESS);
        private final Deque<Runnable> releases = new ArrayDeque<>();
        private MemorySegment service;

        private MemorySegment openCollection() throws IOException {
            service = own(pointer(Function.secret_service_get_sync, 0, NULL, error), Function.g_object_unref);
            checkResult(!isNull(service), "connect to Secret Service");
            final var collection = own(
                    pointer(Function.secret_collection_for_alias_sync, service, string("default"), 0, NULL, error),
                    Function.g_object_unref);
            checkResult(!isNull(collection), "open the default collection");
            return collection;
        }

        private MemorySegment search(final MemorySegment collection, final String namespace, final String key)
                throws IOException {
            // g_str_hash/equal make the borrowed UTF-8 strings the keys (rather than their addresses).
            final var attributes = own(
                    pointer(Function.g_hash_table_new, pointer(Function.g_str_hash), pointer(Function.g_str_equal)),
                    Function.g_hash_table_unref);
            number(Function.g_hash_table_insert, attributes, string(NAMESPACE_ATTRIBUTE), string(namespace));
            number(Function.g_hash_table_insert, attributes, string(KEY_ATTRIBUTE), string(key));
            final var items = pointer(
                    Function.secret_collection_search_sync, collection, NULL, attributes, SEARCH_ALL, NULL, error);
            if (!isNull(items)) {
                releases.push(
                        () -> calls.invoke(Function.g_list_free_full, items, pointer(Function.g_object_unref_address)));
            }
            checkResult(true, "search for item"); // A NULL list without a GError means no match.
            return items;
        }

        private MemorySegment call(
                final MemorySegment proxy, final String method, final MemorySegment parameters, final String replyType)
                throws IOException {
            final var reply = own(
                    pointer(Function.g_dbus_proxy_call_sync, proxy, string(method), parameters, 0, -1, NULL, error),
                    Function.g_variant_unref);
            checkResult(!isNull(reply), method);
            if (number(Function.g_variant_is_of_type, reply, string(replyType)) == 0) {
                throw new IOException("Invalid Linux OS vault reply to " + method);
            }
            return reply;
        }

        private void rejectPrompt(final MemorySegment reply, final int index) throws IOException {
            if (!isRootPath(reply, index)) {
                throw new IOException("Linux OS vault operation requires an interactive prompt; no prompt was shown");
            }
        }

        private boolean isRootPath(final MemorySegment reply, final int index) {
            final var child = pointer(Function.g_variant_get_child_value, reply, sizeArg(index));
            try {
                final var length = arena.allocate(size);
                final var path = pointer(Function.g_variant_get_string, child, length);
                return readSize(length) == 1 && view(path, 1).get(JAVA_BYTE, 0) == '/';
            } finally {
                calls.invoke(Function.g_variant_unref, child);
            }
        }

        private MemorySegment own(final MemorySegment value, final Function unref) {
            if (!isNull(value)) {
                releases.push(() -> calls.invoke(unref, value));
            }
            return value;
        }

        private void checkResult(final boolean success, final String operation) throws IOException {
            final var nativeError = error.get(ADDRESS, 0);
            if (!isNull(nativeError)) {
                // Native error text can be service-controlled; do not surface it or any secret metadata.
                calls.invoke(Function.g_error_free, nativeError);
                error.set(ADDRESS, 0, NULL);
                throw new IOException("Linux OS vault could not " + operation);
            }
            if (!success) {
                throw new IOException("Linux OS vault could not " + operation);
            }
        }

        private MemorySegment string(final String text) {
            return arena.allocateFrom(text);
        }

        private MemorySegment variantString(final String text) {
            return pointer(Function.g_variant_new_string, string(text));
        }

        private MemorySegment entry(final String key, final MemorySegment value) {
            return pointer(Function.g_variant_new_dict_entry, variantString(key), value);
        }

        private MemorySegment array(final MemorySegment... values) {
            return pointer(Function.g_variant_new_array, NULL, pointers(values), sizeArg(values.length));
        }

        private MemorySegment pointers(final MemorySegment... values) {
            final var result = arena.allocate(ADDRESS, values.length);
            for (int i = 0; i < values.length; i++) {
                result.setAtIndex(ADDRESS, i, values[i]);
            }
            return result;
        }

        @Override
        public void close() {
            try (arena) {
                while (!releases.isEmpty()) {
                    releases.pop().run();
                }
            }
        }
    }

    @FunctionalInterface
    interface Calls {
        Object invoke(Function function, Object... args);
    }

    private enum Kind {
        POINTER,
        INT,
        SIZE,
        VOID,
        SYMBOL;

        private MemoryLayout layout(final ValueLayout size) {
            return switch (this) {
                case POINTER -> ADDRESS;
                case INT -> JAVA_INT;
                case SIZE -> size;
                default -> throw new IllegalStateException("Not a C value: " + this);
            };
        }
    }

    enum Function {
        secret_service_get_sync(Kind.POINTER, Kind.INT, Kind.POINTER, Kind.POINTER),
        secret_collection_for_alias_sync(
                Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.INT, Kind.POINTER, Kind.POINTER),
        secret_collection_get_locked(Kind.INT, Kind.POINTER),
        secret_item_get_locked(Kind.INT, Kind.POINTER),
        secret_collection_search_sync(
                Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.INT, Kind.POINTER, Kind.POINTER),
        secret_item_load_secret_sync(Kind.INT, Kind.POINTER, Kind.POINTER, Kind.POINTER),
        secret_item_get_secret(Kind.POINTER, Kind.POINTER),
        secret_value_get(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        secret_value_new(Kind.POINTER, Kind.POINTER, Kind.SIZE, Kind.POINTER),
        secret_value_unref(Kind.VOID, Kind.POINTER),
        secret_service_ensure_session_sync(Kind.INT, Kind.POINTER, Kind.POINTER, Kind.POINTER),
        secret_service_encode_dbus_secret(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        secret_service_unlock_sync(Kind.INT, Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_dbus_proxy_call_sync(
                Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.INT, Kind.INT, Kind.POINTER, Kind.POINTER),
        g_variant_new_string(Kind.POINTER, Kind.POINTER),
        g_variant_new_boolean(Kind.POINTER, Kind.INT),
        g_variant_new_variant(Kind.POINTER, Kind.POINTER),
        g_variant_new_dict_entry(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_variant_new_array(Kind.POINTER, Kind.POINTER, Kind.POINTER, Kind.SIZE),
        g_variant_new_tuple(Kind.POINTER, Kind.POINTER, Kind.SIZE),
        g_variant_is_of_type(Kind.INT, Kind.POINTER, Kind.POINTER),
        g_variant_get_child_value(Kind.POINTER, Kind.POINTER, Kind.SIZE),
        g_variant_get_string(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_variant_unref(Kind.VOID, Kind.POINTER),
        g_hash_table_new(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_hash_table_insert(Kind.INT, Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_hash_table_unref(Kind.VOID, Kind.POINTER),
        g_str_hash(Kind.SYMBOL),
        g_str_equal(Kind.SYMBOL),
        g_list_prepend(Kind.POINTER, Kind.POINTER, Kind.POINTER),
        g_list_free(Kind.VOID, Kind.POINTER),
        g_list_free_full(Kind.VOID, Kind.POINTER, Kind.POINTER),
        g_object_unref(Kind.VOID, Kind.POINTER),
        g_object_unref_address(Kind.SYMBOL),
        g_error_free(Kind.VOID, Kind.POINTER);

        private final Kind result;
        private final Kind[] arguments;

        Function(final Kind result, final Kind... arguments) {
            this.result = result;
            this.arguments = arguments;
        }

        private FunctionDescriptor descriptor(final ValueLayout size) {
            final var layouts = new MemoryLayout[arguments.length];
            for (int i = 0; i < layouts.length; i++) {
                layouts[i] = arguments[i].layout(size);
            }
            return result == Kind.VOID
                    ? FunctionDescriptor.ofVoid(layouts)
                    : FunctionDescriptor.of(result.layout(size), layouts);
        }
    }
}
