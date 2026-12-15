/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.notifications.tray;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ia.agent.notifications.Notice;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

/** Exercises real GTK responses and menu activation; run with xvfb-run on headless Linux. */
@EnabledOnOs(OS.LINUX)
@Isolated("GTK and Gio adapters own process-wide native state")
class LinuxTrayTest {
    private static final FunctionDescriptor POINTER_POINTER = FunctionDescriptor.of(ADDRESS, ADDRESS);
    private static final FunctionDescriptor INT_POINTER_POINTER = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS);
    private static final FunctionDescriptor VOID_POINTER = FunctionDescriptor.ofVoid(ADDRESS);
    private static final FunctionDescriptor VOID_POINTER_INT = FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT);
    private static final FunctionDescriptor VOID_POINTER_POINTER_POINTER =
            FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS);

    @Test
    void gtkUpdatesOnlyTheUnreadSubmenu(@TempDir final Path directory) throws Exception {
        try (final var gtk = new NativeGtk(directory)) {
            final var root = gtk.segment("menu");
            final var controls = gtk.children(root);
            assertEquals(4, controls.size());
            assertEquals("Unread notifications", gtk.label(controls.get(1)));
            assertEquals("Acknowledge unread activity (not approval)", gtk.label(controls.get(2)));
            assertEquals("Quit notifications service", gtk.label(controls.getLast()));
            final var submenu = (MemorySegment) gtk.call("gtk_menu_item_get_submenu", POINTER_POINTER, controls.get(1));
            assertEquals(
                    List.of("No unread notifications"),
                    gtk.children(submenu).stream().map(gtk::label).toList());

            final var notice = new Notice(1, "session", "Question", "input_required", "main", 1, null);
            gtk.tray.updateNotices(List.of(notice));
            assertEquals(controls, gtk.children(root));
            final var rows = gtk.children(submenu);
            assertEquals(2, rows.size());
            assertEquals("Dismiss", gtk.label(rows.getLast()));
            gtk.call("gtk_menu_item_activate", VOID_POINTER, rows.getLast());
            assertEquals(List.of(notice), gtk.tray.dismissed());

            gtk.tray.updateNotices(List.of());
            assertEquals(controls, gtk.children(root));
            assertEquals(
                    List.of("No unread notifications"),
                    gtk.children(submenu).stream().map(gtk::label).toList());
        }
    }

    @Test
    void legacyQuitCancelsByDefaultAndOnWindowCloseThenAccepts(@TempDir final Path directory) throws Exception {
        try (final var gtk = new NativeGtk(directory)) {
            gtk.activateQuit();
            final var dialog = gtk.segment("quitDialog");
            assertNotEquals(0, dialog.address());
            assertFalse(gtk.tray.closed());
            gtk.tray.poll(); // Creation/activation returns without a nested GTK loop.
            gtk.activateQuit();
            assertEquals(dialog.address(), gtk.segment("quitDialog").address());
            final var button = (MemorySegment) gtk.call("gtk_window_get_default_widget", POINTER_POINTER, dialog);
            assertEquals(-6, (int) gtk.call("gtk_dialog_get_response_for_widget", INT_POINTER_POINTER, dialog, button));
            gtk.respond(-6);
            assertFalse(gtk.tray.closed());
            assertEquals(0, gtk.segment("quitDialog").address());

            gtk.activateQuit();
            gtk.call("gtk_window_close", VOID_POINTER, gtk.segment("quitDialog"));
            for (int i = 0; i < 20 && gtk.segment("quitDialog").address() != 0; i++) {
                gtk.tray.poll();
                Thread.sleep(10);
            }
            assertEquals(0, gtk.segment("quitDialog").address());
            assertFalse(gtk.tray.closed());

            gtk.activateQuit();
            gtk.respond(-3);
            assertTrue(gtk.tray.closed());
            assertEquals(0, gtk.segment("quitDialog").address());
            gtk.activateQuit();
            assertEquals(0, gtk.segment("quitDialog").address());
        }
    }

    @Test
    void gioQuitCallbackAndDetailsHaveIndependentLifecycles(@TempDir final Path directory) throws Exception {
        try (final var gtk = new NativeGtk(directory)) {
            final var requestQuit = LinuxTray.class.getDeclaredMethod("requestQuit");
            requestQuit.setAccessible(true);
            try (final var menu = new GioNotificationMenu(notice -> {}, notice -> {}, () -> {}, () -> {
                try {
                    requestQuit.invoke(gtk.tray);
                } catch (final ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            })) {
                final var details = LinuxTray.class.getDeclaredMethod("showDetails", Notice.class);
                details.setAccessible(true);
                details.invoke(gtk.tray, new Notice(1, "session", "Question", "input_required", "main", 1, null));
                final var detailDialog = gtk.segment("dialog");
                gtk.activateGioQuit(menu);
                gtk.activateGioQuit(menu);
                menu.checkCallback();
                assertNotEquals(
                        detailDialog.address(), gtk.segment("quitDialog").address());
                gtk.respond(-4); // GTK_RESPONSE_DELETE_EVENT cancels too.
                assertFalse(gtk.tray.closed());
                assertEquals(detailDialog.address(), gtk.segment("dialog").address());
                assertEquals(List.of(), gtk.tray.dismissed());
                gtk.activateGioQuit(menu);
                gtk.respond(-3);
                assertTrue(gtk.tray.closed());
                assertEquals(detailDialog.address(), gtk.segment("dialog").address());
            }
            gtk.tray.close();
            gtk.tray.close();
            assertEquals(0, gtk.segment("dialog").address());
            assertEquals(0, gtk.segment("quitDialog").address());
        }
        // Shutdown with an unanswered confirmation destroys it before releasing callback stubs.
        try (final var gtk = new NativeGtk(directory)) {
            gtk.activateQuit();
            gtk.tray.close();
            gtk.tray.close();
            assertEquals(0, gtk.segment("quitDialog").address());
            final var field = LinuxTray.class.getDeclaredField("arena");
            field.setAccessible(true);
            assertFalse(((Arena) field.get(gtk.tray)).scope().isAlive());
        }
    }

    @SuppressWarnings("restricted")
    private static final class NativeGtk implements AutoCloseable {
        private final Arena arena = Arena.ofConfined();
        private final SymbolLookup symbols;
        private final LinuxTray tray;

        private NativeGtk(final Path directory) {
            try {
                symbols = SymbolLookup.libraryLookup("libgtk-3.so.0", arena);
                // Skip only unavailable native prerequisites, not production constructor failures.
                SymbolLookup.libraryLookup("libayatana-appindicator3.so.1", arena);
            } catch (final IllegalArgumentException missing) {
                arena.close();
                abort("GTK3/legacy AppIndicator is not installed.");
                throw missing;
            }
            final var initialized =
                    (int) call("gtk_init_check", INT_POINTER_POINTER, MemorySegment.NULL, MemorySegment.NULL);
            if (initialized == 0) {
                arena.close();
            }
            assumeTrue(initialized != 0, "GTK requires a display (use xvfb-run).");
            tray = new LinuxTray(directory.resolve("icon.png"), LinuxTray.Backend.GTK3);
        }

        private MemorySegment segment(final String name) throws Exception {
            final var field = LinuxTray.class.getDeclaredField(name);
            field.setAccessible(true);
            return (MemorySegment) field.get(tray);
        }

        private void activateQuit() throws Exception {
            call(
                    "gtk_menu_item_activate",
                    VOID_POINTER,
                    children(segment("menu")).getLast());
        }

        private List<MemorySegment> children(final MemorySegment menu) {
            final var children = (MemorySegment) call("gtk_container_get_children", POINTER_POINTER, menu);
            try {
                final var items = new ArrayList<MemorySegment>();
                for (var node = children; node.address() != 0; ) {
                    final var link = node.reinterpret(2 * ADDRESS.byteSize());
                    items.add(link.getAtIndex(ADDRESS, 0));
                    node = link.getAtIndex(ADDRESS, 1);
                }
                return items;
            } finally {
                call("g_list_free", VOID_POINTER, children);
            }
        }

        private String label(final MemorySegment item) {
            final var label = (MemorySegment) call("gtk_menu_item_get_label", POINTER_POINTER, item);
            return label.reinterpret(4096).getString(0);
        }

        private void activateGioQuit(final GioNotificationMenu menu) {
            call(
                    "g_action_group_activate_action",
                    VOID_POINTER_POINTER_POINTER,
                    menu.actions(),
                    arena.allocateFrom("quit"),
                    MemorySegment.NULL);
        }

        private void respond(final int response) throws Exception {
            call("gtk_dialog_response", VOID_POINTER_INT, segment("quitDialog"), response);
            tray.poll();
        }

        private Object call(final String name, final FunctionDescriptor descriptor, final Object... arguments) {
            try {
                return Linker.nativeLinker()
                        .downcallHandle(symbols.find(name).orElseThrow(), descriptor)
                        .invokeWithArguments(arguments);
            } catch (final RuntimeException | Error failure) {
                throw failure;
            } catch (final Throwable failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public void close() {
            try {
                tray.close();
            } finally {
                arena.close();
            }
        }
    }
}
