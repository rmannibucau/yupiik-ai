/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.notifications.tray;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

import io.yupiik.ia.agent.notifications.Notice;
import io.yupiik.ia.agent.notifications.NotificationPresentation;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** Tests the exported native model/actions directly, without requiring a desktop or AppIndicator. */
@EnabledOnOs(OS.LINUX)
class GioNotificationMenuTest {
    private static final FunctionDescriptor ITEMS_CHANGED =
            FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);
    private static final FunctionDescriptor CONNECT =
            FunctionDescriptor.of(JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT);
    private static final FunctionDescriptor VOID_POINTER_LONG = FunctionDescriptor.ofVoid(ADDRESS, JAVA_LONG);
    private static final FunctionDescriptor VOID_POINTER = FunctionDescriptor.ofVoid(ADDRESS);
    private static final FunctionDescriptor VOID_POINTER_POINTER_POINTER =
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS);
    private static final FunctionDescriptor POINTER_POINTER = FunctionDescriptor.of(ADDRESS, ADDRESS);
    private static final FunctionDescriptor POINTER_POINTER_POINTER = FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS);
    private static final FunctionDescriptor POINTER_POINTER_INT_POINTER =
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS);
    private static final FunctionDescriptor POINTER_POINTER_INT_POINTER_POINTER =
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
    private static final FunctionDescriptor INT_POINTER = FunctionDescriptor.of(JAVA_INT, ADDRESS);
    private static final FunctionDescriptor INT_POINTER_POINTER = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS);

    @Test
    void exportsPairedRowsIconsAndExactSnapshotActions() {
        try (final var gio = new NativeGio()) {
            final var opened = new ArrayList<Notice>();
            final var dismissed = new ArrayList<Notice>();
            final var acknowledged = new AtomicBoolean();
            final var quit = new AtomicBoolean();
            try (final var menu = new GioNotificationMenu(
                    opened::add, dismissed::add, () -> acknowledged.set(true), () -> quit.set(true))) {
                final var first = new Notice(1, "one", "Approval & <plain>", "approval_required", "main", 1, null);
                final var second = new Notice(1, "one", "Question", "input_required", "btw", 2, null);
                final var third = new Notice(1, "two", "Complete", "turn_end", "main", 3, null);
                final var notices = List.of(first, second, third);
                menu.updateNotices(notices);
                assertEquals(4, gio.count(menu));
                assertEquals("Unread notifications", gio.attribute(menu, 1, "label"));
                final var submenu = gio.submenu(menu);
                assertEquals(6, gio.rows(submenu).size());
                for (int i = 0; i < notices.size(); i++) {
                    assertEquals(
                            NotificationPresentation.preview(notices.get(i)), gio.attribute(submenu, 2 * i, "label"));
                    assertEquals("Dismiss", gio.attribute(submenu, 1 + 2 * i, "label"));
                    assertTrue(gio.hasAttribute(submenu, 2 * i, "icon"));
                    assertTrue(gio.hasAttribute(submenu, 1 + 2 * i, "icon"));
                }
                final var oldAction = gio.attribute(submenu, 3, "action");
                gio.activate(menu, oldAction);
                assertTrue(opened.isEmpty());
                final var replacement = new Notice(1, "one", "Newer question", "input_required", "btw", 4, null);
                menu.updateNotices(List.of(first, replacement, third));
                assertEquals(List.of(second), dismissed);
                assertFalse(gio.hasAction(menu, oldAction));
                assertNotEquals(oldAction, gio.attribute(submenu, 3, "action"));
                gio.activate(menu, gio.attribute(submenu, 2, "action"));
                assertEquals(List.of(replacement), opened);
                assertEquals(List.of(second), dismissed);
                gio.activate(menu, gio.attribute(menu, 2, "action"));
                gio.activate(menu, gio.attribute(menu, 3, "action"));
                assertTrue(acknowledged.get());
                assertTrue(quit.get());
                menu.checkCallback();
                for (int i = 0; i < 100; i++) {
                    menu.updateNotices(notices);
                }
                menu.updateSummary("YCA - 2 unread sessions");
                menu.updateSummary("YCA - 2 unread sessions");
                assertEquals("YCA - 2 unread sessions", gio.attribute(menu, 0, "label"));
                menu.updateNotices(List.of());
                assertEquals(4, gio.count(menu));
                assertEquals(1, gio.rows(submenu).size());
                assertEquals("No unread notifications", gio.attribute(submenu, 0, "label"));
                assertFalse(gio.hasAttribute(submenu, 0, "action"));
                assertEquals("YCA - 2 unread sessions", gio.attribute(menu, 0, "label"));
            }
            // Releasing native action owners also releases the callback singleton.
            try (final var menu = new GioNotificationMenu(opened::add, dismissed::add, () -> {}, () -> {})) {
                assertEquals(4, gio.count(menu));
            }
        }
    }

    @Test
    @SuppressWarnings("restricted") // Observe actual GMenuModel changes at the native boundary.
    void updatesNeverRemoveOrReinsertRootControls() throws Exception {
        try (final var gio = new NativeGio();
                final var menu = new GioNotificationMenu(notice -> {}, notice -> {}, () -> {}, () -> {})) {
            final var changes = new ArrayList<String>();
            final var actions = menu.actions();
            final var acknowledge = gio.lookupAction(menu, "acknowledge");
            final var quit = gio.lookupAction(menu, "quit");
            final var submenu = gio.submenu(menu);
            final var descriptor = ITEMS_CHANGED;
            final var callback = MethodHandles.lookup()
                    .findStatic(
                            GioNotificationMenuTest.class,
                            "changed",
                            descriptor.toMethodType().insertParameterTypes(0, List.class))
                    .bindTo(changes);
            final var stub = Linker.nativeLinker().upcallStub(callback, descriptor, gio.arena);
            final var signal = (long) gio.call(
                    "g_signal_connect_data",
                    CONNECT,
                    menu.menu(),
                    gio.arena.allocateFrom("items-changed"),
                    stub,
                    MemorySegment.NULL,
                    MemorySegment.NULL,
                    0);
            try {
                final var notice = new Notice(1, "one", "Approval", "approval_required", "main", 1, null);
                menu.updateNotices(List.of(notice));
                menu.updateSummary("YCA - 1 unread session");
                menu.updateNotices(List.of(notice, new Notice(1, "two", "Done", "turn_end", "main", 2, null)));
                menu.updateNotices(List.of());
                menu.updateSummary("YCA - no unread activity");
                assertEquals(List.of(), changes, "Live updates must not structurally change the root controls");
                assertEquals(actions, menu.actions());
                assertEquals(acknowledge, gio.lookupAction(menu, "acknowledge"));
                assertEquals(quit, gio.lookupAction(menu, "quit"));
                assertEquals(submenu.address(), gio.submenu(menu).address());
                assertEquals("indicator.acknowledge", gio.attribute(menu, gio.count(menu) - 2, "action"));
                assertEquals("indicator.quit", gio.attribute(menu, gio.count(menu) - 1, "action"));
            } finally {
                gio.call("g_signal_handler_disconnect", VOID_POINTER_LONG, menu.menu(), signal);
            }
        }
    }

    private static void changed(
            final List<String> changes,
            final MemorySegment model,
            final int position,
            final int removed,
            final int added,
            final MemorySegment data) {
        changes.add(position + ":" + removed + ":" + added);
    }

    @Test
    void containsCallbackFailuresAtNativeBoundary() {
        try (final var gio = new NativeGio();
                final var menu = new GioNotificationMenu(
                        notice -> {},
                        notice -> {},
                        () -> {
                            throw new IllegalStateException("callback failed");
                        },
                        () -> {})) {
            gio.activate(menu, "indicator.acknowledge");
            assertEquals(
                    "callback failed",
                    assertThrows(IllegalStateException.class, menu::checkCallback)
                            .getMessage());
        }
    }

    @Test
    void disconnectsActionsRetainedByNativeExporters() {
        try (final var gio = new NativeGio()) {
            final var acknowledged = new AtomicBoolean();
            final var menu =
                    new GioNotificationMenu(notice -> {}, notice -> {}, () -> acknowledged.set(true), () -> {});
            final var actions = menu.actions();
            gio.call("g_object_ref", POINTER_POINTER, actions);
            try {
                menu.close();
                gio.call(
                        "g_action_group_activate_action",
                        VOID_POINTER_POINTER_POINTER,
                        actions,
                        gio.arena.allocateFrom("acknowledge"),
                        MemorySegment.NULL);
                assertFalse(acknowledged.get());
            } finally {
                menu.close();
                gio.call("g_object_unref", VOID_POINTER, actions);
            }
        }
    }

    @SuppressWarnings("restricted") // Tests the native GMenu/GAction boundary, just like the production FFM adapter.
    private static final class NativeGio implements AutoCloseable {
        private final Arena arena = Arena.ofConfined();
        private final SymbolLookup symbols;

        private NativeGio() {
            SymbolLookup loaded;
            try {
                loaded = SymbolLookup.libraryLookup("libgio-2.0.so.0", arena);
            } catch (final IllegalArgumentException unavailable) {
                arena.close();
                abort("Native Gio library is not installed.");
                throw unavailable;
            }
            symbols = loaded;
        }

        private int count(final GioNotificationMenu menu) {
            return rows(menu.menu()).size();
        }

        private List<Row> rows(final MemorySegment model) {
            final var result = new ArrayList<Row>();
            final var size = (int) call("g_menu_model_get_n_items", INT_POINTER, model);
            for (int i = 0; i < size; i++) {
                final var section = (MemorySegment) call(
                        "g_menu_model_get_item_link",
                        POINTER_POINTER_INT_POINTER,
                        model,
                        i,
                        arena.allocateFrom("section"));
                if (section.address() == 0) {
                    result.add(new Row(model, i));
                } else {
                    try {
                        result.addAll(rows(section));
                    } finally {
                        call("g_object_unref", VOID_POINTER, section);
                    }
                }
            }
            // The root retains all linked sections throughout each test operation.
            return result;
        }

        private record Row(MemorySegment model, int index) {}

        private MemorySegment submenu(final GioNotificationMenu menu) {
            final var row = rows(menu.menu()).get(1);
            final var submenu = (MemorySegment) call(
                    "g_menu_model_get_item_link",
                    POINTER_POINTER_INT_POINTER,
                    row.model(),
                    row.index(),
                    arena.allocateFrom("submenu"));
            assertNotEquals(0, submenu.address());
            call("g_object_unref", VOID_POINTER, submenu);
            return submenu; // Borrowed from the root model.
        }

        private MemorySegment value(final MemorySegment model, final int index, final String name) {
            final var row = rows(model).get(index);
            return (MemorySegment) call(
                    "g_menu_model_get_item_attribute_value",
                    POINTER_POINTER_INT_POINTER_POINTER,
                    row.model(),
                    row.index(),
                    arena.allocateFrom(name),
                    MemorySegment.NULL);
        }

        private String attribute(final GioNotificationMenu menu, final int index, final String name) {
            return attribute(menu.menu(), index, name);
        }

        private String attribute(final MemorySegment model, final int index, final String name) {
            final var value = value(model, index, name);
            assertNotEquals(0, value.address());
            try {
                final var text = (MemorySegment)
                        call("g_variant_get_string", POINTER_POINTER_POINTER, value, MemorySegment.NULL);
                return text.reinterpret(4096).getString(0);
            } finally {
                call("g_variant_unref", VOID_POINTER, value);
            }
        }

        private boolean hasAttribute(final MemorySegment model, final int index, final String name) {
            final var value = value(model, index, name);
            if (value.address() == 0) {
                return false;
            }
            call("g_variant_unref", VOID_POINTER, value);
            return true;
        }

        private void activate(final GioNotificationMenu menu, final String action) {
            call(
                    "g_action_group_activate_action",
                    VOID_POINTER_POINTER_POINTER,
                    menu.actions(),
                    arena.allocateFrom(action.substring("indicator.".length())),
                    MemorySegment.NULL);
        }

        private MemorySegment lookupAction(final GioNotificationMenu menu, final String name) {
            return (MemorySegment) call(
                    "g_action_map_lookup_action", POINTER_POINTER_POINTER, menu.actions(), arena.allocateFrom(name));
        }

        private boolean hasAction(final GioNotificationMenu menu, final String action) {
            return (int) call(
                            "g_action_group_has_action",
                            INT_POINTER_POINTER,
                            menu.actions(),
                            arena.allocateFrom(action.substring("indicator.".length())))
                    != 0;
        }

        private Object call(final String name, final FunctionDescriptor descriptor, final Object... args) {
            try {
                return Linker.nativeLinker()
                        .downcallHandle(symbols.find(name).orElseThrow(), descriptor)
                        .invokeWithArguments(args);
            } catch (final RuntimeException | Error e) {
                throw e;
            } catch (final Throwable e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() {
            arena.close();
        }
    }
}
