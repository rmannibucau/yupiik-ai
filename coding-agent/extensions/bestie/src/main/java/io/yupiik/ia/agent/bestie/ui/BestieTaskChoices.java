/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Projects owner-visible task-editor hints, not runtime availability or admission. */
public final class BestieTaskChoices implements BestieManagement.Port {
    public static final String PAGE = "task-choices";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern PROVIDER_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Pattern TOOL = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/@+~-]{0,191}");
    private static final Pattern DOMAIN = Pattern.compile("(?:[A-Za-z0-9.-]+|\\[[A-Fa-f0-9:]+\\]):[0-9]{1,5}");

    private final BestieManagement.Owner owner;
    private final Supplier<BestieConfigurationService.Resolved> configuration;
    private final Supplier<KnowledgeChoices> knowledge;

    public BestieTaskChoices(
            final BestieManagement.Owner owner, final Supplier<BestieConfigurationService.Resolved> configuration) {
        this(owner, configuration, () -> new KnowledgeChoices(List.of(), List.of()));
    }

    public BestieTaskChoices(
            final BestieManagement.Owner owner,
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final BestieKnowledgePage knowledge) {
        this(owner, configuration, knowledge::taskChoices);
    }

    private BestieTaskChoices(
            final BestieManagement.Owner owner,
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final Supplier<KnowledgeChoices> knowledge) {
        this.owner = Objects.requireNonNull(owner);
        this.configuration = Objects.requireNonNull(configuration);
        this.knowledge = Objects.requireNonNull(knowledge);
    }

    @Override
    public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner requester, final String target) {
        return read(requester, target, "");
    }

    CompletionStage<BestieManagement.View> read(
            final BestieManagement.Owner requester, final String target, final String agent) {
        if (!owner.equals(requester)) {
            throw new SecurityException("Task choices require the management owner");
        }
        final var resolved = configuration.get();
        final var effective = resolved.effective();
        final var bestie = section(effective.get("bestie"));
        final var policies = section(bestie.get("executionPolicies"));
        final var policy = section(policies.get(target));
        final var selected = !target.isEmpty() && policies.get(target) instanceof Map<?, ?>;
        final var revision = resolved.snapshot().revision();
        final var git = section(bestie.get("git"));
        final var grants = section(git.get("grants"));
        final var credentials = section(bestie.get("credentialReferences"));
        final var network = section(section(effective.get("sandbox")).get("network"));
        final var agents =
                items(effective.get("agents")).map(BestieTaskChoices::section).toList();
        final var projects = ids(section(bestie.get("projects")));
        final var dataPolicies = ids(section(bestie.get("dataPolicies")));
        final var knowledgeChoices = knowledge.get();
        return completedFuture(new BestieManagement.View(
                PAGE,
                revision,
                "available",
                "Configured choices are advisory. Task validation and runtime admission still apply.",
                List.of(
                        row(
                                revision,
                                "agent",
                                "Agent",
                                values(agents.stream().map(profile -> profile.get("name")), ID)),
                        row(revision, "project", "Project", projects),
                        row(revision, "modelRef", "Model reference", modelRefs(effective.get("provider"))),
                        row(revision, "dataPolicy", "Data policy", dataPolicies),
                        row(revision, "executionPolicy", "Execution policy", ids(policies)),
                        row(revision, "mode", "Mode", List.of("PLAN", "BUILD")),
                        row(revision, "tools", "Tools", tools(policy, agents, agent)),
                        row(
                                revision,
                                "knowledge.references.id",
                                "Knowledge entries",
                                values(knowledgeChoices.entries().stream(), ID)),
                        row(
                                revision,
                                "knowledge.providerExceptions.sourceId",
                                "Knowledge sources",
                                values(knowledgeChoices.sources().stream(), ID)),
                        row(revision, "knowledge.providerExceptions.policyId", "Data policies", dataPolicies),
                        row(
                                revision,
                                "knowledge.scopes.kind",
                                "Knowledge scope kinds",
                                List.of("owner-global", "project")),
                        row(revision, "knowledge.scopes.id", "Scope projects", projects),
                        row(revision, "conflicts", "Conflicting tasks", ids(section(bestie.get("tasks")))),
                        row(
                                revision,
                                "credentials",
                                "Credential references",
                                bounded(strings(items(policy.get("credentials")), ID)
                                        .filter(id -> Boolean.TRUE.equals(
                                                section(credentials.get(id)).get("enabled"))))),
                        row(
                                revision,
                                "gitGrants",
                                "Git grants",
                                Boolean.TRUE.equals(git.get("privateBridge"))
                                        ? bounded(strings(items(policy.get("gitGrants")), ID)
                                                .filter(id -> Boolean.TRUE.equals(
                                                        section(grants.get(id)).get("enabled"))))
                                        : List.of()),
                        row(
                                revision,
                                "allowedDomains",
                                "Network destinations",
                                selected ? values(items(network.get("allowedDomains")), DOMAIN) : List.of())),
                List.of()));
    }

    private static List<String> tools(final Map<?, ?> policy, final List<Map<?, ?>> agents, final String agent) {
        final var policyTools = strings(items(policy.get("tools")), TOOL);
        if (agent.isEmpty()) {
            return bounded(policyTools); // Preserve policy-only discovery for existing callers.
        }
        final var profiles = agents.stream()
                .filter(profile -> agent.equals(profile.get("name")))
                .toList();
        final Set<String> agentTools = profiles.size() == 1
                ? strings(items(profiles.getFirst().get("tools")), TOOL).collect(Collectors.toSet())
                : Set.of();
        return bounded(policyTools.filter(agentTools::contains));
    }

    record KnowledgeChoices(List<String> entries, List<String> sources) {}

    @Override
    public CompletionStage<BestieManagement.Result> mutate(
            final BestieManagement.Owner requester, final BestieManagement.Command command) {
        throw new SecurityException("Task choice discovery is read-only");
    }

    private static BestieManagement.Row row(
            final String revision, final String id, final String title, final List<String> values) {
        return new BestieManagement.Row(id, revision, title, Map.of("values", values), List.of());
    }

    private static List<String> modelRefs(final Object providerSection) {
        final var config = section(providerSection);
        final var providers =
                items(config.get("providers")).map(BestieTaskChoices::section).toList();
        return bounded(
                providers.isEmpty()
                        ? models("default", config)
                        : providers.stream()
                                .filter(provider -> provider.get("id") instanceof String id
                                        && PROVIDER_ID.matcher(id).matches())
                                .flatMap(provider -> models((String) provider.get("id"), provider)));
    }

    private static Stream<String> models(final String provider, final Map<?, ?> config) {
        return strings(
                        Stream.concat(
                                Stream.of(config.get("model")),
                                items(config.get("models"))
                                        .map(model -> section(model).get("model"))),
                        MODEL)
                .map(model -> "$" + provider + "/" + model);
    }

    private static List<String> ids(final Map<?, ?> definitions) {
        return values(definitions.keySet().stream(), ID);
    }

    private static List<String> values(final Stream<?> items, final Pattern pattern) {
        return bounded(strings(items, pattern));
    }

    private static List<String> bounded(final Stream<String> choices) {
        return choices.distinct().sorted().limit(1000).toList();
    }

    private static Stream<String> strings(final Stream<?> items, final Pattern pattern) {
        return items.filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(value -> pattern.matcher(value).matches());
    }

    private static Map<?, ?> section(final Object value) {
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private static Stream<?> items(final Object value) {
        return value instanceof List<?> list ? list.stream() : Stream.empty();
    }
}
