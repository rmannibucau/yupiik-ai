/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static io.yupiik.ia.agent.bestie.configuration.BestieLearningLimitsConfiguration.RESERVED_INPUT_TOKENS;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatRoutes;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.llm.client.model.Usage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** One-shot tool-free adapter. Owns only the derived task client; the application client is borrowed. */
public final class ExistingProviderLearner implements BestieLearningService.Provider {
    private final ChatClient client;
    private final ChatSettings settings;
    private final KnowledgePolicy.Destination destination;
    private final JsonMapper mapper;
    private final LearningRouteQualification qualification;
    private final Clock clock;

    public ExistingProviderLearner(
            final ChatClient client,
            final ChatSettings settings,
            final KnowledgePolicy.Destination destination,
            final JsonMapper mapper,
            final LearningRouteQualification qualification,
            final Clock clock) {
        this.client = Objects.requireNonNull(client);
        this.settings = Objects.requireNonNull(settings);
        this.destination = Objects.requireNonNull(destination);
        this.mapper = mapper;
        this.qualification = qualification;
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public BestieLearningService.ProviderResponse extract(
            final BestieLearningService.Request input, final BestieLearningService.BeforeDispatch dispatch)
            throws IOException {
        final var progress = new Progress();
        try {
            guard(destination.equals(input.destination()), "Learning destination changed");
            if ((qualification == null && input.accountingPolicy() == null) || mapper == null) {
                throw new LocalStateGuard(dispatchRejectionReason());
            }
            final var transportReason = transportRejectionReason();
            if (transportReason != null) {
                throw new LocalStateGuard(transportReason);
            }
            guard(
                    settings.providerId() != null
                            && settings.model() != null
                            && !settings.model().startsWith("$")
                            && settings.variant() == null
                            && settings.sampling() == null,
                    "Exact literal learning route required");
            guard(input.maxOutputTokens() > 0, "Invalid learning output cap");
            Objects.requireNonNull(dispatch);
            final var budget = new Budget(input, dispatch, progress);
            // Do not use context measurement/listeners as authority or share an ordinary transport.
            try (final var task = client.forTask(budget)) {
                progress.stage = Stage.TASK_CREATED;
                var failed = false;
                try {
                    final var wireRequest = new ChatCompletionRequest(
                            settings.model(),
                            List.of(
                                    Message.system(Objects.requireNonNull(input.instructions())),
                                    Message.user("Evidence:\n" + Objects.requireNonNull(input.evidence())
                                            + "\nCatalog context:\n" + Objects.requireNonNull(input.catalogContext()))),
                            null,
                            null,
                            false,
                            null,
                            null,
                            input.maxOutputTokens(),
                            null,
                            Map.of(),
                            null,
                            settings);
                    final var started = System.nanoTime();
                    final var remainingMillis = input.deadlineEpochMilli() - clock.millis();
                    final BooleanSupplier expired = () -> clock.millis() >= input.deadlineEpochMilli()
                            || remainingMillis <= 0
                            || (System.nanoTime() - started) / 1_000_000 >= remainingMillis;
                    progress.stage = Stage.CHAT_ENTERED; // Local call only, NOT wire send.
                    final var result =
                            input.accountingPolicy() == null ? task.chat(wireRequest) : task.chat(wireRequest, expired);
                    progress.stage = Stage.RESPONSE_RETURNED;
                    if (input.accountingPolicy() != null) {
                        guard(!expired.getAsBoolean(), "Original learning deadline expired");
                    }
                    progress.stage = Stage.RESPONSE_VALIDATION;
                    guard(
                            result != null
                                    && result.message() != null
                                    && result.message().content() instanceof String
                                    && (result.message().toolCalls() == null
                                            || result.message().toolCalls().isEmpty()),
                            "Learning requires a text-only response");
                    final var usage = budget.responseUsage();
                    return new BestieLearningService.ProviderResponse(
                            (String) result.message().content(),
                            usage == null ? -1 : Math.toIntExact(Math.max(usage.promptTokens(), usage.contextInput())),
                            usage == null ? -1 : Math.toIntExact(usage.completionTokens()));
                } catch (final RuntimeException | IOException | InterruptedException primary) {
                    failed = true;
                    throw primary; // TWR keeps close failures suppressed on this original primary.
                } finally {
                    if (!failed) {
                        progress.stage = Stage.TASK_CLOSE;
                    }
                }
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            final var failure = new IOException("Learning interrupted", interrupted);
            failure.addSuppressed(new ExtractionFailure(progress.stage, Kind.INTERRUPTED));
            throw failure;
        } catch (final RuntimeException | IOException primary) {
            primary.addSuppressed(new ExtractionFailure(progress.stage, kind(primary)));
            throw primary;
        }
    }

    private enum Stage {
        BEFORE_TASK_CREATION,
        TASK_CREATED,
        CHAT_ENTERED,
        RESERVATION_COMPLETE,
        RESPONSE_RETURNED,
        RESPONSE_VALIDATION,
        TASK_CLOSE
    }

    private enum Kind {
        LOCAL_GUARD,
        TIMEOUT,
        INTERRUPTED,
        UNKNOWN
    }

    private static final class Progress {
        private Stage stage = Stage.BEFORE_TASK_CREATION;
    }

    private static final class LocalGuard extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private LocalGuard(final String message) {
            super(message);
        }
    }

    private static final class LocalStateGuard extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private LocalStateGuard(final String message) {
            super(message);
        }
    }

    private static void guard(final boolean valid, final String message) {
        if (!valid) {
            throw new LocalGuard(message);
        }
    }

    private static Kind kind(final Exception failure) {
        if (failure instanceof HttpTimeoutException || failure instanceof SocketTimeoutException) {
            return Kind.TIMEOUT;
        }
        if (failure instanceof InterruptedIOException) {
            return Kind.INTERRUPTED;
        }
        return failure instanceof LocalGuard || failure instanceof LocalStateGuard ? Kind.LOCAL_GUARD : Kind.UNKNOWN;
    }

    // A stackless, causeless, fixed-code marker preserves the thrown primary's identity/type/text.
    // TWR has already attached the original close failure before this marker is appended.
    private static final class ExtractionFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String reason;

        private ExtractionFailure(final Stage stage, final Kind kind) {
            super("Learning extraction failed", null, false, false);
            reason = reason(stage, kind);
        }
    }

    // Package-private solely for the internal service diagnostic contract, never a public API.
    // No cause traversal or message/class/status inference. Suppression-disabled primaries fall back
    // to the existing generic extraction-failed phase rather than replacing the original exception.
    static String failureReason(final Exception primary) {
        final var suppressed = primary.getSuppressed();
        for (var index = suppressed.length - 1; index >= 0; index--) {
            if (suppressed[index] instanceof ExtractionFailure failure) {
                return failure.reason;
            }
        }
        return null;
    }

    private static String reason(final Stage stage, final Kind kind) {
        return "extraction-failed:" + stage.name() + ":" + kind.name();
    }

    private static final Set<String> FAILURE_REASONS = failureReasons();

    private static Set<String> failureReasons() {
        final var reasons = new HashSet<String>();
        for (final var stage : Stage.values()) {
            for (final var kind : Kind.values()) {
                reasons.add(reason(stage, kind));
            }
        }
        return Set.copyOf(reasons);
    }

    // Shared only with the closed observation validator; accepts no arbitrary suffix or message.
    static boolean isFailureReason(final String reason) {
        return reason != null && FAILURE_REASONS.contains(reason);
    }

    private final class Budget implements TaskDispatchBudget {
        private final int output;
        private final BestieLearningService.Request input;
        private final BestieLearningService.BeforeDispatch dispatch;
        private final Progress progress;
        private LearningRouteQualification.Bounds bounds;
        private boolean reserved;
        private Usage observedUsage;
        private Usage settledUsage;

        private Budget(
                final BestieLearningService.Request input,
                final BestieLearningService.BeforeDispatch dispatch,
                final Progress progress) {
            this.progress = progress;
            this.input = input;
            this.output = input.maxOutputTokens();
            this.dispatch = dispatch;
        }

        @Override
        public boolean sharedDialect() {
            // Dialect and owner-configured headers are transport choices, not accounting modes.
            return true;
        }

        @Override
        public boolean allowsRetries() {
            // Learning reserves one attempt per source; subsequent attempts require batch admission.
            return false;
        }

        @Override
        public long inputLimit() {
            return input.accountingPolicy() == null
                    ? 32768
                    : input.accountingPolicy().maxRequestBytes();
        }

        @Override
        public int outputLimit() {
            return output;
        }

        @Override
        public String reserve(
                final ChatCompletionRequest request, final ProviderConfiguration provider, final ApiFlavor flavor) {
            throw new LocalStateGuard("Exact wire qualification required");
        }

        @Override
        public String reserveWire(
                final ChatCompletionRequest request,
                final ProviderConfiguration provider,
                final ApiFlavor flavor,
                final byte[] body) {
            guard(!reserved && bounds == null, "No implicit learning retry authorized");
            guard(body.length <= inputLimit(), "Learning wire byte ceiling exceeded");
            guard(
                    output <= provider.outputTokens()
                            && (long) output + RESERVED_INPUT_TOKENS <= provider.contextWindow(),
                    "Learning output exceeds provider capacity");
            guard(
                    flavor == ChatRoutes.taskFlavor(provider.api(), provider.baseUrl())
                            && settings.providerId().equals(provider.id())
                            && settings.model().equals(request.model())
                            && Objects.equals(request.maxTokens(), output),
                    "Learning route changed");
            guard(
                    destination.equals(BestieWorkerSessionFactory.knowledgeDestination(
                            provider.id(), BestieLearningSettings.fingerprint(provider, mapper), request.model())),
                    "Learning configuration changed");
            guard(
                    provider.providerSpecificOptions() == null
                            || provider.providerSpecificOptions().isBlank(),
                    "Ambient learning capabilities denied");
            if (input.accountingPolicy() == null) {
                bounds = Objects.requireNonNull(qualification.qualify(provider, request.model(), flavor, body));
                guard(
                        bounds.inputTokens() <= RESERVED_INPUT_TOKENS && bounds.outputTokens() <= output,
                        "Runtime qualification exceeds durable learning reservation");
            } else {
                input.accountingPolicy().checkRoute(provider, request.model());
                input.accountingPolicy().checkTime(clock.instant());
                final var now = clock.millis();
                guard(
                        input.batchId() != null
                                && now < input.deadlineEpochMilli()
                                && provider.timeoutSeconds() * 1000L <= input.deadlineEpochMilli() - now,
                        "Finite provider timeout must fit original batch deadline");
            }
            // This callback independently rechecks live consent, deadline, accounting and disclosure,
            // then durably reserves this attempt. No send is possible if it fails.
            dispatch.run();
            reserved = true;
            progress.stage = Stage.RESERVATION_COMPLETE; // Callback return, NOT transport evidence.
            return "learning-single-attempt";
        }

        @Override
        public void observeUsage(final String operation, final Usage reported) {
            guard(reserved && "learning-single-attempt".equals(operation), "Unknown learning operation");
            observedUsage = reported;
        }

        @Override
        public void settle(final String operation, final Usage reported) {
            guard(reserved && "learning-single-attempt".equals(operation), "Unknown learning operation");
            if (bounds != null
                    && bounds.settlement() == LearningRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL
                    && Math.max(reported.promptTokens(), reported.contextInput()) <= bounds.inputTokens()
                    && reported.completionTokens() <= bounds.outputTokens()) {
                settledUsage = reported; // Ledger settles only after schema validation and publication.
            }
        }

        private Usage responseUsage() {
            if (input.accountingPolicy() == null) {
                return settledUsage;
            }
            // Observation is diagnostic only; paid and free reservations keep their existing accounting.
            return input.accountingPolicy().costBudgetDisabled() ? observedUsage : null;
        }
    }

    /** Default remains unsupported, even when single-attempt transport is configured. */
    public static String dispatchRejectionReason() {
        final var transport = transportRejectionReason();
        return transport != null
                ? transport
                : "unsupported-capability: learning tokenizer/framing and billable input/output bounds "
                        + "are not qualified for the exact route; price and consent alone do not authorize dispatch";
    }

    public static String transportRejectionReason() {
        // The mandatory forTask client uses SingleAttemptTaskTransport on JVM and native.
        // Core checks TaskTransportQualification on the final endpoint/request before reserveWire.
        // This route-independent guard has no endpoint; it does not qualify a provider route.
        return null;
    }
}
