/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.gitproxy.EmbeddedGitProxy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Owner metadata only. Upstream values never enter a run specification or a worker. */
public final class BestieGitPolicy {
    public static final String PIN = "bestie.git-selection.v1";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern SECRET = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");
    private static final Pattern REF = Pattern.compile("refs/heads/[A-Za-z0-9][A-Za-z0-9_/-]{0,190}");
    private static final Pattern PREFIX = Pattern.compile("(?:[A-Za-z0-9_.-]+/)+");
    private static final Pattern SEPARATOR = Pattern.compile("/");
    private final Supplier<BestieConfigurationService.Resolved> configuration;
    private final Supplier<Pkcs12Vault> vault;
    private final JsonMapper mapper;

    public BestieGitPolicy(
            final Supplier<BestieConfigurationService.Resolved> configuration,
            final Supplier<Pkcs12Vault> vault,
            final JsonMapper mapper) {
        this.configuration = Objects.requireNonNull(configuration);
        this.vault = Objects.requireNonNull(vault);
        this.mapper = Objects.requireNonNull(mapper);
    }

    @JsonModel
    public record Grant(
            @Property(documentation = "Owner revision of this Git grant, used to detect changes after admission.")
            String revision,

            @Property(documentation = "Whether authorized tasks may select this Git grant.")
            boolean enabled,

            @Property(documentation = "Repository alias exposed to tasks through the Git bridge.")
            String alias,

            @Property(documentation = "Upstream repository URL to which this grant is bound.")
            String upstream,

            @Property(documentation = "Repository access level: read or mediated-publication.")
            String permission,

            @Property(documentation = "Whether access is unauthenticated. If true, omit secret and authentication.")
            boolean anonymous,

            @Property(
                    documentation =
                            "Named secret reference for authenticated upstream requests, not the credential itself.")
            String secret,

            @Property(
                    documentation =
                            "Upstream authentication mode. Use authorization-header for an authenticated grant.")
            String authentication,

            @Property(
                    documentation =
                            "Required single-ref publication contract for mediated-publication; omit for read grants.")
            Publication publication) {
        public Grant {
            require(revision != null && ID.matcher(revision).matches());
            require(alias != null && ID.matcher(alias).matches());
            // Coarse forwarding is not qualified single-ref publication with durable intent/receipts.
            // Reject explicit writes rather than silently downgrading the owner's permission.
            require(("read".equals(permission) && publication == null)
                    || ("mediated-publication".equals(permission) && publication != null));
            new EmbeddedGitProxy.Grant(URI.create(upstream), false);
            require(
                    anonymous
                            ? secret == null && authentication == null
                            : secret != null
                                    && SECRET.matcher(secret).matches()
                                    && "authorization-header".equals(authentication));
        }
    }

    /** Explicit owner contract, never inferred from Git advertisement or a coarse write permission. */
    @JsonModel
    public record Publication(
            @Property(documentation = "Exact branch ref to which mediated publication is allowed.")
            String ref,

            @Property(documentation = "Repository-relative path prefixes under which publication may change files.")
            List<String> allowPathPrefixes,

            @Property(documentation = "Maximum number of publications across the logical run, not per invocation.")
            int publications,

            @Property(documentation = "Absolute UTC deadline for publication, as an ISO-8601 instant.")
            String deadline,

            @Property(
                    documentation =
                            "Owner declaration of the receiver's expected-old-ref contract: QUALIFIED_GIT_EXPECTED_OLD.")
            String receiverContract) {
        public Publication {
            require(ref != null && REF.matcher(ref).matches() && !ref.contains("//") && !ref.endsWith("/"));
            require(allowPathPrefixes != null && !allowPathPrefixes.isEmpty() && allowPathPrefixes.size() <= 32);
            allowPathPrefixes = List.copyOf(allowPathPrefixes);
            require(allowPathPrefixes.stream().distinct().count() == allowPathPrefixes.size());
            for (final var prefix : allowPathPrefixes) {
                require(prefix != null
                        && prefix.length() <= 1024
                        && PREFIX.matcher(prefix).matches());
                for (final var component : SEPARATOR.split(prefix)) {
                    require(!component.equals(".")
                            && !component.equals("..")
                            && !component.endsWith(".")
                            && !component.equalsIgnoreCase(".git")
                            && !component.equalsIgnoreCase(".github")
                            && !component.equalsIgnoreCase(".gitmodules")
                            && !component.equalsIgnoreCase("security")
                            && !component.equalsIgnoreCase("security.md")
                            && !component.equalsIgnoreCase("security.txt"));
                }
            }
            require(publications > 0 && publications <= 128);
            require(deadline != null && Instant.parse(deadline).toString().equals(deadline));
            require("QUALIFIED_GIT_EXPECTED_OLD".equals(receiverContract));
        }

        public BestieGitPublicationLedger.Limits allowance() {
            return new BestieGitPublicationLedger.Limits(publications, deadline);
        }
    }

    @JsonModel
    public record Settings(
            @Property(documentation = "Enable mediated Git access through the private worker bridge.")
            boolean privateBridge,

            @Property(documentation = "Owner-defined repository grants, keyed by grant ID.")
            Map<String, Grant> grants) {
        public Settings {
            grants = grants == null ? Map.of() : Map.copyOf(grants);
            require(grants.size() <= 32
                    && grants.keySet().stream().allMatch(id -> ID.matcher(id).matches()));
        }
    }

    @JsonModel
    public record Selected(Grant grant, String credentialRevision) {
        public Selected {
            Objects.requireNonNull(grant);
            require(grant.enabled()
                    && (grant.anonymous()
                            ? credentialRevision == null
                            : credentialRevision != null && !credentialRevision.isBlank()));
        }
    }

    @JsonModel
    public record Pin(Map<String, Selected> grants) {
        public Pin {
            grants = Map.copyOf(Objects.requireNonNull(grants));
            require(grants.size() <= 32);
            require(grants.values().stream()
                            .map(s -> s.grant().alias())
                            .distinct()
                            .count()
                    == grants.size());
            // The ledger is logical-run scoped, not a fresh allowance per repository or attempt.
            require(grants.values().stream()
                            .map(s -> s.grant().publication())
                            .filter(Objects::nonNull)
                            .map(Publication::allowance)
                            .distinct()
                            .count()
                    <= 1);
        }
    }

    public Pin select(final TaskDefinition task) {
        final var requested = task.restrictions() == null || task.restrictions().gitGrants() == null
                ? List.<String>of()
                : task.restrictions().gitGrants();
        require(requested.size() <= 32 && requested.stream().distinct().count() == requested.size());
        if (requested.isEmpty()) {
            return new Pin(Map.of());
        }
        require(task.restrictions().tools() != null
                && task.restrictions().tools().contains("bash"));
        require(Duration.parse(task.limits().maxInvocationDuration()).compareTo(Duration.ofMinutes(15)) <= 0);
        final var bestie = object(configuration.get().effective().get("bestie"));
        final var settings = mapper.fromString(Settings.class, mapper.toString(bestie.get("git")));
        require(settings != null && settings.privateBridge());
        final var policies = object(bestie.get("executionPolicies"));
        final var policy = object(policies.get(task.executionPolicy()));
        require(policy.get("gitGrants") instanceof List<?> ceiling && ceiling.containsAll(requested));
        final var selected = new HashMap<String, Selected>();
        for (final var id : requested) {
            final var grant = settings.grants().get(id);
            require(grant != null && grant.enabled());
            final String revision;
            if (grant.anonymous()) {
                revision = null;
            } else {
                final var credentials = vault.get();
                // Admission can hold coordinator locks: it must never initiate hidden input.
                require(credentials.isUnlocked());
                revision = credentials.revisions().entries().get(grant.secret());
                if (revision == null) {
                    throw new SecurityException("Git credential unavailable");
                }
            }
            selected.put(id, new Selected(grant, revision));
        }
        return new Pin(selected);
    }

    public Pin retained(final RunSpec spec) {
        final var encoded = spec.pins().get(PIN);
        require(encoded != null);
        return Objects.requireNonNull(mapper.fromString(Pin.class, encoded));
    }

    public void revalidate(final RunSpec spec) {
        if (retained(spec).grants().values().stream().anyMatch(s -> !s.grant().anonymous())) {
            require(vault.get().isUnlocked());
        }
        require(retained(spec).equals(select(spec.task())));
    }

    public String authorization(final RunSpec spec, final String alias, final URI upstream) {
        revalidate(spec);
        final var selected = retained(spec).grants().values().stream()
                .filter(s -> s.grant().alias().equals(alias)
                        && URI.create(s.grant().upstream()).equals(upstream))
                .findFirst()
                .orElseThrow(() -> new SecurityException("Git alias unavailable"));
        if (selected.grant().anonymous()) {
            return null;
        }
        final var result = new String[1];
        vault.get()
                .authorizedUse((name, revision) -> {
                    require(selected.grant().secret().equals(name)
                            && selected.credentialRevision().equals(revision));
                    // The vault owns its lock here. Do not reenter it or acquire coordinator locks.
                })
                .use(selected.grant().secret(), selected.credentialRevision(), chars -> {
                    require(chars.length > 0 && chars.length <= 8192);
                    for (final var c : chars) {
                        require(c >= 32 && c <= 126);
                    }
                    result[0] = new String(chars);
                    require(!result[0].isBlank());
                });
        return result[0];
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(final Object value) {
        require(value instanceof Map<?, ?>);
        return (Map<String, Object>) value;
    }

    private static void require(final boolean condition) {
        if (!condition) {
            throw new SecurityException("Git owner authority unavailable or changed");
        }
    }
}
