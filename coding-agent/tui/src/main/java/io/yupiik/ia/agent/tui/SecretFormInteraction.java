/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.tui;

import dev.tamboui.style.Color;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.Text;
import dev.tamboui.tui.event.Event;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.PasteEvent;
import dev.tamboui.widgets.paragraph.Paragraph;
import io.yupiik.ia.agent.core.shell.ShellIO.SecretDraft;
import io.yupiik.ia.agent.core.shell.ShellIO.SecretForm;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** A terminal-only form. Only the name and fixed labels are passed to rendering. */
final class SecretFormInteraction {
    private static final int NAME = 0;
    private static final int VALUE = 1;
    private static final int SUBMIT = 2;
    private static final int CANCEL = 3;

    private final SecretForm spec;
    private final HiddenInput value;
    private final StringBuilder name;
    private final CompletableFuture<Optional<SecretDraft>> result = new CompletableFuture<>();
    private int focus;
    private String notice = "Draft - not saved";
    private boolean discard;
    private String submittedName;

    SecretFormInteraction(final SecretForm spec, final HiddenInput value) {
        this.spec = spec;
        this.value = value;
        this.name = new StringBuilder(spec.fixedName());
        this.focus = spec.fixedName().isEmpty() ? NAME : VALUE;
        value.result().whenComplete((answer, failure) -> {
            if (failure != null) {
                result.completeExceptionally(failure);
            } else if (answer.isEmpty()) {
                result.complete(Optional.empty());
            } else {
                final var chars = answer.orElseThrow();
                if (!result.complete(Optional.of(new SecretDraft(submittedName, chars)))) {
                    Arrays.fill(chars, '\0');
                }
            }
        });
        result.whenComplete((answer, failure) -> {
            if (result.isCancelled()) {
                value.close();
            }
        });
    }

    CompletableFuture<Optional<SecretDraft>> result() {
        return result;
    }

    void accept(final Event event) {
        if (result.isDone()) {
            return;
        }
        if (event instanceof PasteEvent) {
            value.erase();
            notice = "Paste blocked. Type the value.";
            return;
        }
        if (!(event instanceof final KeyEvent key)) {
            return;
        }
        if (key.isCtrlC() || (key.hasCtrl() && key.isCharIgnoreCase('d'))) {
            value.close();
            return;
        }
        if (key.hasCtrl() || key.hasAlt()) {
            return;
        }
        if (key.isKey(KeyCode.ESCAPE)) {
            if (discard || (!value.hasInput() && name.toString().equals(spec.fixedName()))) {
                value.close();
            } else {
                value.erase();
                discard = true;
                notice = "Value cleared. Esc discards draft; Tab continues.";
            }
            return;
        }
        if (discard && !key.isKey(KeyCode.TAB)) {
            return;
        }
        if (key.isKey(KeyCode.TAB)) {
            if (discard) {
                discard = false;
                notice = "Draft - not saved";
            }
            final var first = spec.fixedName().isEmpty() ? NAME : VALUE;
            focus = first + Math.floorMod(focus - first + (key.hasShift() ? -1 : 1), CANCEL - first + 1);
        } else if (key.isKey(KeyCode.ENTER)) {
            switch (focus) {
                case SUBMIT -> {
                    final var id = name.toString();
                    final var error = spec.nameError().apply(id);
                    if (error.isPresent()) {
                        value.erase();
                        notice = error.orElseThrow();
                        focus = NAME;
                    } else if (!value.hasInput()) {
                        notice = "Enter a new value.";
                        focus = VALUE;
                    } else {
                        submittedName = id;
                        value.accept(key);
                    }
                }
                case CANCEL -> value.close();
                default -> notice = "Tab to a button, then press Enter.";
            }
        } else if (focus == NAME && spec.fixedName().isEmpty()) {
            if (key.isKey(KeyCode.BACKSPACE) && !name.isEmpty()) {
                name.deleteCharAt(name.length() - 1);
            } else if (key.code() == KeyCode.CHAR && name.length() < 128) {
                final var cp = key.codePoint();
                if ((cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9') || cp == '_') {
                    name.append((char) cp);
                } else {
                    notice = "Use only letters, digits and underscore.";
                }
            }
        } else if (focus == VALUE) {
            value.accept(key, () -> {
                value.erase();
                discard = true;
                notice = "Invalid input. Value cleared. Tab continues.";
            });
        }
    }

    void render(final Frame frame, final Color border) {
        final var inner = Modal.box(frame, Modal.rect(frame, 76, 13, 0.5), spec.title(), border);
        if (inner == null) {
            return;
        }
        final var rows = new ArrayList<String>();
        final var nameWidth = Math.max(0, inner.width() - 8);
        rows.add(marker(NAME) + "Name: " + name.substring(Math.max(0, name.length() - nameWidth)));
        rows.add(marker(VALUE) + "Value: [hidden]");
        rows.add(marker(SUBMIT) + "[" + spec.submitLabel() + "]");
        rows.add(marker(CANCEL) + "[Cancel]");
        final var controlHeight = Math.min(rows.size(), Math.max(1, inner.height() - 2));
        final var first = Math.clamp(focus - controlHeight + 1, 0, rows.size() - controlHeight);
        final var visible = new ArrayList<>(rows.subList(first, first + controlHeight));
        if (inner.height() >= 7) {
            appendWrapped(visible, notice, inner.width());
            visible.add("Tab / Shift+Tab | Esc: discard");
        } else {
            visible.add(discard ? "Esc discard / Tab edit" : "Tab / Shift+Tab  Esc");
            visible.add(notice);
        }
        appendWrapped(visible, "Catalog: " + spec.catalogRevision(), inner.width());
        if (!spec.entryRevision().equals(spec.catalogRevision())) {
            appendWrapped(visible, "Entry: " + spec.entryRevision(), inner.width());
        }
        frame.renderWidget(
                Paragraph.builder().text(Text.raw(String.join("\n", visible))).build(), inner);
    }

    private String marker(final int control) {
        return focus == control ? "> " : "  ";
    }

    private void appendWrapped(final ArrayList<String> rows, final String text, final int width) {
        for (int i = 0; i < text.length(); i += width) {
            rows.add(text.substring(i, Math.min(i + width, text.length())));
        }
    }
}
