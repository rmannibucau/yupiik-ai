/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;

class BestieTuiSecretsTest {
    @Test
    void hiddenInputDefaultsFailClosedWithoutReadLineFallbackOrUnlock() {
        final var fixture = new Fixture();
        final var io = new Input(false, true);
        assertFalse(io.hiddenInputAvailable());
        assertThrows(
                Exception.class,
                () -> io.readHidden("Password").toCompletableFuture().join());
        for (final var action :
                List.of(BestieManagement.Action.UNLOCK, BestieManagement.Action.SAVE, BestieManagement.Action.DELETE)) {
            final var result = fixture.ui
                    .apply(new ShellEnv(null, io, null, null), fixture.view(), action, "TOKEN")
                    .toCompletableFuture()
                    .join();
            assertInstanceOf(ShellOutcome.Error.class, result);
        }
        assertEquals(0, io.lines);
        assertTrue(fixture.commands.isEmpty());
    }

    @Test
    void savePollsPendingPersistAndErasesBothHiddenInputsWithoutEchoingResult() {
        final var fixture = new Fixture();
        final var io = new Input(true, true);
        final var secret = "PRIVATE-VALUE".toCharArray();
        final var password = "PRIVATE-PASSWORD".toCharArray();
        io.hidden.add(Optional.of(secret));
        io.hidden.add(Optional.of(password));
        final var done = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.SAVE, "TOKEN")
                .toCompletableFuture();
        assertFalse(done.isDone());
        assertEquals(2, fixture.commands.size());
        final var save = fixture.commands.getFirst();
        assertEquals("catalog7", save.expectedRevision());
        assertEquals("entry3", save.targetRevision());
        assertEquals("TOKEN", save.target());
        assertTrue(save.consent());
        assertEquals(Map.of("value", "PRIVATE-VALUE"), save.input());
        final var answer = fixture.commands.getLast();
        assertEquals(BestieManagement.Action.UNLOCK, answer.action());
        assertEquals(Map.of("challengeId", "challenge1", "password", "PRIVATE-PASSWORD"), answer.input());
        assertArrayEquals(new char[secret.length], secret);
        assertArrayEquals(new char[password.length], password);
        assertTrue(io.confirmation.contains("catalog7 / entry entry3"));
        assertFalse(io.confirmation.contains("PRIVATE"));
        fixture.scheduled.removeFirst().run();
        final var message =
                assertInstanceOf(ShellOutcome.Status.class, done.join()).message();
        assertFalse(message.contains("PRIVATE"));
        assertTrue(fixture.scheduled.isEmpty());
        assertEquals(0, io.lines);
    }

    @Test
    void nativeFormBindsNameAndValueToTheObservedRevisionThenAnswersPersistChallenge() {
        final var fixture = new Fixture();
        final var io = new Input(true, true);
        final var value = "PRIVATE-VALUE".toCharArray();
        final var password = "PRIVATE-PASSWORD".toCharArray();
        io.draft = new ShellIO.SecretDraft("NEW_TOKEN", value);
        io.hidden.add(Optional.of(password));
        final var done = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.SAVE, "")
                .toCompletableFuture();
        assertEquals("Add secret", io.form.submitLabel());
        assertTrue(io.form.nameError().apply("TOKEN").isPresent());
        assertTrue(io.form.nameError().apply("NEW_TOKEN").isEmpty());
        assertNull(io.confirmation, "The form's explicit submit supplies consent");
        final var write = fixture.commands.getFirst();
        assertEquals("NEW_TOKEN", write.target());
        assertEquals("catalog7", write.expectedRevision());
        assertEquals("catalog7", write.targetRevision());
        assertTrue(write.consent());
        assertFalse(write.requestId().isBlank());
        assertEquals(Map.of("value", "PRIVATE-VALUE"), write.input());
        assertEquals(BestieManagement.Action.UNLOCK, fixture.commands.getLast().action());
        assertArrayEquals(new char[value.length], value);
        assertArrayEquals(new char[password.length], password);
        fixture.scheduled.removeFirst().run();
        assertTrue(assertInstanceOf(ShellOutcome.Status.class, done.join())
                .message()
                .contains("saved"));
        assertEquals(2, fixture.commands.size());
    }

    @Test
    void decliningConfirmationDoesNotReadHiddenOrMutate() {
        final var fixture = new Fixture();
        final var io = new Input(true, false);
        assertEquals(
                ShellOutcome.none(),
                fixture.ui
                        .apply(
                                new ShellEnv(null, io, null, null),
                                fixture.view(),
                                BestieManagement.Action.DELETE,
                                "TOKEN")
                        .toCompletableFuture()
                        .join());
        assertTrue(fixture.commands.isEmpty());
        assertEquals(0, io.hiddenReads);
    }

    @Test
    void passwordCancellationSendsOnlyChallengeIdentityAndStopsPolling() {
        final var fixture = new Fixture();
        final var io = new Input(true, true);
        io.hidden.add(Optional.of("PRIVATE-VALUE".toCharArray()));
        io.hidden.add(Optional.empty());
        final var result = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.SAVE, "TOKEN")
                .toCompletableFuture()
                .join();
        assertInstanceOf(ShellOutcome.Status.class, result);
        assertEquals(
                Map.of("challengeId", "challenge1", "cancel", true),
                fixture.commands.getLast().input());
        assertTrue(fixture.scheduled.isEmpty());
    }

    @Test
    void unlockRequiresExplicitConfirmationAndUsesEmptyInputThenChallengeAnswer() {
        final var fixture = new Fixture();
        final var io = new Input(true, true);
        io.hidden.add(Optional.of("PRIVATE-PASSWORD".toCharArray()));
        final var result = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.UNLOCK, "")
                .toCompletableFuture();
        assertEquals(Map.of(), fixture.commands.getFirst().input());
        assertEquals("challenge1", fixture.commands.getLast().input().get("challengeId"));
        fixture.scheduled.removeFirst().run();
        assertInstanceOf(ShellOutcome.Status.class, result.join());
    }

    @Test
    void existingChallengeIsAnsweredWithoutInitiatingAnotherUnlock() {
        final var fixture = new Fixture();
        fixture.challenge = true;
        final var io = new Input(true, true);
        io.hidden.add(Optional.of("PRIVATE-PASSWORD".toCharArray()));
        final var result = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.UNLOCK, "")
                .toCompletableFuture();
        assertEquals(1, fixture.commands.size());
        assertEquals("challenge1", fixture.commands.getFirst().input().get("challengeId"));
        fixture.scheduled.removeFirst().run();
        assertInstanceOf(ShellOutcome.Status.class, result.join());
    }

    @Test
    void removalUsesBothDisplayedRevisionsAndEmptyInput() {
        final var fixture = new Fixture();
        final var io = new Input(true, true);
        final var result = fixture.ui
                .apply(new ShellEnv(null, io, null, null), fixture.view(), BestieManagement.Action.DELETE, "TOKEN")
                .toCompletableFuture()
                .join();
        assertInstanceOf(ShellOutcome.Status.class, result);
        final var command = fixture.commands.getFirst();
        assertEquals(BestieManagement.Action.DELETE, command.action());
        assertEquals("catalog7", command.expectedRevision());
        assertEquals("entry3", command.targetRevision());
        assertTrue(command.input().isEmpty());
        assertEquals(0, io.hiddenReads);
    }

    private static final class Fixture implements BestieManagement.Port {
        private final List<BestieManagement.Command> commands = new ArrayList<>();
        private final ArrayDeque<Runnable> scheduled = new ArrayDeque<>();
        private final CompletableFuture<BestieManagement.Result> pending = new CompletableFuture<>();
        private boolean challenge;
        private final BestieTuiSecrets ui = new BestieTuiSecrets(
                new BestieManagement(Map.of("secrets", this)),
                () -> new BestieManagement.Owner("owner"),
                Runnable::run,
                (delay, task) -> scheduled.add(task));

        private BestieManagement.View view() {
            final var rows = new ArrayList<BestieManagement.Row>();
            rows.add(new BestieManagement.Row(
                    "TOKEN",
                    "entry3",
                    "TOKEN",
                    Map.of("preview", "ab****yz"),
                    List.of(BestieManagement.Action.SAVE, BestieManagement.Action.DELETE)));
            if (challenge) {
                rows.add(new BestieManagement.Row(
                        "challenge1",
                        "catalog7",
                        "Password",
                        Map.of("challengeId", "challenge1", "purpose", "PERSIST"),
                        List.of()));
            }
            return new BestieManagement.View(
                    "secrets", "catalog7", "available", "Metadata only", rows, List.of(BestieManagement.Action.SAVE));
        }

        @Override
        public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String target) {
            return completedFuture(view());
        }

        @Override
        public CompletionStage<BestieManagement.Result> mutate(
                final BestieManagement.Owner owner, final BestieManagement.Command command) {
            commands.add(command);
            if (command.action() == BestieManagement.Action.SAVE) {
                challenge = true;
                return pending;
            }
            if (command.action() == BestieManagement.Action.UNLOCK
                    && command.input().isEmpty()) {
                challenge = true;
            } else {
                challenge = false;
                pending.complete(
                        new BestieManagement.Result("saved", "PRIVATE-VALUE", Map.of("password", "PRIVATE-PASSWORD")));
            }
            return completedFuture(new BestieManagement.Result("answered", "PRIVATE-PASSWORD", Map.of()));
        }
    }

    private static final class Input implements ShellIO {
        private final boolean available;
        private final boolean consent;
        private final ArrayDeque<Optional<char[]>> hidden = new ArrayDeque<>();
        private int lines;
        private int hiddenReads;
        private String confirmation;
        private SecretDraft draft;
        private SecretForm form;

        private Input(final boolean available, final boolean consent) {
            this.available = available;
            this.consent = consent;
        }

        @Override
        public boolean hiddenInputAvailable() {
            return available;
        }

        @Override
        public boolean secretFormAvailable() {
            return draft != null;
        }

        @Override
        public CompletionStage<Optional<SecretDraft>> readSecretForm(final SecretForm form) {
            this.form = form;
            return completedFuture(Optional.of(draft));
        }

        @Override
        public CompletionStage<Optional<char[]>> readHidden(final String prompt) {
            if (!available) {
                return ShellIO.super.readHidden(prompt);
            }
            hiddenReads++;
            return completedFuture(hidden.removeFirst());
        }

        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            lines++;
            fail("No plain input is permitted in these secret operations");
            return completedFuture(Optional.empty());
        }

        @Override
        public CompletionStage<Boolean> confirm(final String question) {
            fail("Use exact revision confirmation picker");
            return completedFuture(false);
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> choices) {
            confirmation = choices.getLast();
            return completedFuture(consent ? Optional.of(confirmation) : Optional.empty());
        }

        @Override
        public ApprovalGate approvalGate() {
            return null;
        }

        @Override
        public FeedbackGate feedbackGate() {
            return null;
        }
    }
}
