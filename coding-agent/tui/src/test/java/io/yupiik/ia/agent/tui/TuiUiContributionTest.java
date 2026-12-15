package io.yupiik.ia.agent.tui;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

class TuiUiContributionTest {
    @Test
    void generatedBindingInjectsSelectedContribution() {
        final var selected = profile(List.of(new TuiUiContribution.Page(
                "activity", "Activity", env -> CompletableFuture.completedFuture(ShellOutcome.none()))));
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, TuiUiContribution.class, () -> selected))
                        .register(new FusionModule() {
                            @Override
                            public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                                return (runtime, bean) -> bean instanceof ProvidedInstanceBean<?>
                                        || bean.type() == TuiSlashCommands.class
                                        || bean.type() == TabManager.class;
                            }

                            @Override
                            public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                                return (runtime, listener) -> false;
                            }
                        })
                        .start();
                final var commands = container.lookup(TuiSlashCommands.class)) {
            assertSame(selected, commands.instance().contribution().orElseThrow());
            assertTrue(commands.instance().commands().stream()
                    .anyMatch(it -> it.spec().name().equals("/manage")));
        }
    }

    @Test
    void codingDoesNotExposeManagement() {
        assertTrue(new TuiSlashCommands(new TabManager(), Optional.empty())
                .commands().stream().noneMatch(it -> it.spec().name().equals("/manage")));
    }

    @Test
    void managementUsesExistingAsyncPickerAndTheSuppliedEnvironment() {
        final var picked = new CompletableFuture<Optional<String>>();
        final var calls = new AtomicInteger();
        final var io = new ShellIO() {
            @Override
            public CompletionStage<Optional<String>> pick(final String title, final List<String> options) {
                assertEquals("Companion", title);
                assertEquals(List.of("Activity", "Tasks"), options);
                return picked;
            }

            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                throw new AssertionError();
            }

            @Override
            public CompletionStage<Boolean> confirm(final String prompt) {
                throw new AssertionError();
            }

            @Override
            public ApprovalGate approvalGate() {
                throw new AssertionError();
            }

            @Override
            public FeedbackGate feedbackGate() {
                throw new AssertionError();
            }
        };
        final var environment = new ShellEnv(null, io, null, null);
        final var activity = new TuiUiContribution.Page("activity", "Activity", env -> {
            assertSame(environment, env);
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(ShellOutcome.transcript("revision 7: offline; storage unknown"));
        });
        final var profile = profile(List.of(activity, new TuiUiContribution.Page("tasks", "Tasks", env -> {
            throw new AssertionError("An unselected page must not initialize");
        })));
        final var commands = new TuiSlashCommands(new TabManager(), Optional.of(profile));
        final var command = commands.commands().stream()
                .filter(it -> it.spec().name().equals("/manage"))
                .findFirst()
                .orElseThrow();
        assertEquals(0, calls.get());
        final var result = command.action().apply("", environment).toCompletableFuture();
        assertFalse(result.isDone());
        picked.complete(Optional.of("Activity"));
        assertEquals(ShellOutcome.transcript("revision 7: offline; storage unknown"), result.join());
        assertEquals(1, calls.get());
        assertInstanceOf(
                ShellOutcome.Error.class,
                command.action()
                        .apply("missing", environment)
                        .toCompletableFuture()
                        .join());
        assertEquals(1, calls.get());
        command.action().apply("activity", environment).toCompletableFuture().join();
        assertEquals(2, calls.get());
    }

    @Test
    void duplicateNavigationIsRejectedBeforeActionsRun() {
        final var page = new TuiUiContribution.Page("activity", "Activity", env -> {
            throw new AssertionError();
        });
        assertThrows(
                IllegalArgumentException.class,
                () -> new TuiSlashCommands(new TabManager(), Optional.of(profile(List.of(page, page)))));
    }

    private TuiUiContribution profile(final List<TuiUiContribution.Page> pages) {
        return new TuiUiContribution() {
            @Override
            public String title() {
                return "Companion";
            }

            @Override
            public String welcome() {
                return "# Companion";
            }

            @Override
            public List<Page> pages() {
                return pages;
            }
        };
    }
}
