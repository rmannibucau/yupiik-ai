/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialGrant;
import io.yupiik.ia.agent.core.sandbox.SandboxCredentialResolver;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Owner metadata only until final command launch. Not a broker, token attenuator or provider credential. */
public final class BestieWorkerCredentials {
    /** Protect disposable controller handoffs in this worker's persistent-content redactor. */
    public void registerInvocationCredential(final String value) {
        register.accept(value);
    }

    private static final Pattern KEY = Pattern.compile("bestie\\.workerSecrets\\.[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final String PRIVATE_FILE = "private-file:";
    private final Supplier<Map<String, Reference>> references;
    private final Supplier<Map<String, Set<String>>> policies;
    private final Function<String, Optional<String>> values;
    private final Consumer<String> register;
    private final Supplier<Pkcs12Vault> vault;
    private final JsonMapper mapper;

    public BestieWorkerCredentials(
            final Supplier<Map<String, Reference>> references,
            final Supplier<Map<String, Set<String>>> policies,
            final Function<String, Optional<String>> values,
            final Consumer<String> register,
            final Supplier<Pkcs12Vault> vault,
            final JsonMapper mapper) {
        this.references = Objects.requireNonNull(references);
        this.policies = Objects.requireNonNull(policies);
        this.values = Objects.requireNonNull(values);
        this.register = Objects.requireNonNull(register);
        this.vault = Objects.requireNonNull(vault);
        this.mapper = Objects.requireNonNull(mapper);
    }

    public static BestieWorkerCredentials unavailable(final JsonMapper mapper) {
        return new BestieWorkerCredentials(
                Map::of,
                Map::of,
                key -> Optional.empty(),
                value -> {},
                () -> {
                    throw new SecurityException("Worker vault unavailable");
                },
                mapper);
    }

    public List<SandboxCredentialGrant> select(
            final List<String> requested, final Set<String> ceiling, final String modelRef) {
        return select(requested, null, ceiling, modelRef);
    }

    public List<SandboxCredentialGrant> select(
            final List<String> requested,
            final Map<String, String> environment,
            final Set<String> ceiling,
            final String modelRef) {
        final var ids = requested == null ? List.<String>of() : List.copyOf(requested);
        require(ids.size() <= 32 && Set.copyOf(ids).size() == ids.size() && ceiling.containsAll(ids));
        final var current = references.get();
        final var selected = new HashSet<>(ids);
        final var permitted = new HashMap<String, Set<String>>();
        if (environment != null && !environment.isEmpty()) {
            for (final var id : ceiling) {
                final var reference = current.get(id);
                if (reference != null && TaskSecretReferences.isReference(reference.configurationKey())) {
                    permitted
                            .computeIfAbsent(
                                    TaskSecretReferences.name(reference.configurationKey()), ignored -> new HashSet<>())
                            .add(reference.environment());
                }
            }
        }
        final var bindings = TaskSecretReferences.select(environment == null ? Map.of() : environment, permitted);
        for (final var binding : bindings.entrySet()) {
            final var matches = current.entrySet().stream()
                    .filter(entry -> ceiling.contains(entry.getKey())
                            && binding.getKey().equals(entry.getValue().environment())
                            && ("${secrets." + binding.getValue() + "}")
                                    .equals(entry.getValue().configurationKey()))
                    .map(Map.Entry::getKey)
                    .toList();
            require(matches.size() == 1);
            selected.add(matches.getFirst());
        }
        require(selected.size() <= 32);
        // Resolve metadata only after the whole selection is unambiguous and within the owner ceiling.
        final var destinations = new HashSet<String>();
        for (final var id : selected) {
            final var reference = current.get(id);
            validate(reference, modelRef);
            require(destinations.add(reference.environment()));
        }
        final var grants = selected.stream()
                .sorted()
                .map(id -> grant(id, current.get(id), modelRef))
                .toList();
        require(grants.stream().map(grant -> grant.environment()).distinct().count() == grants.size());
        return grants;
    }

    public void check(final String modelRef, final List<SandboxCredentialGrant> grants) {
        final var current = references.get();
        for (final var retained : grants) {
            require(retained.equals(grant(retained.reference(), current.get(retained.reference()), modelRef)));
        }
    }

    public void checkPolicy(final String policy, final List<SandboxCredentialGrant> grants) {
        if (!grants.isEmpty()) {
            final var ceiling = policies.get().get(policy);
            require(ceiling != null && grants.stream().allMatch(grant -> ceiling.contains(grant.reference())));
        }
    }

    public SandboxCredentialResolver bind(
            final String modelRef, final String policy, final List<SandboxCredentialGrant> grants) {
        return resolver(modelRef, policy, grants, "local-trust");
    }

    String readUrl(final String modelRef, final List<SandboxCredentialGrant> grants) {
        final var current = references.get();
        String mediated = null;
        for (final var retained : grants) {
            final var reference = current.get(retained.reference());
            require(retained.equals(grant(retained.reference(), reference, modelRef)));
            if (HttpsRead.CONTRACT.equals(reference.trustMode())) {
                require(grants.size() == 1);
                mediated = reference.readUrl();
            }
        }
        return mediated;
    }

    String bearerToken(final String modelRef, final String policy, final SandboxCredentialGrant grant) {
        return resolver(modelRef, policy, List.of(grant), HttpsRead.CONTRACT).resolve(grant);
    }

    private SandboxCredentialResolver resolver(
            final String modelRef,
            final String policy,
            final List<SandboxCredentialGrant> grants,
            final String trustMode) {
        final var retained = List.copyOf(grants);
        return requested -> {
            require(retained.contains(requested));
            checkPolicy(policy, retained);
            final var reference = references.get().get(requested.reference());
            require(reference != null && trustMode.equals(reference.trustMode()));
            require(requested.equals(grant(requested.reference(), reference, modelRef)));
            if (TaskSecretReferences.isReference(reference.configurationKey())) {
                return resolveVault(modelRef, policy, retained, requested, reference);
            }
            // Resolve only from the injected source or an explicit protected file, never ambient process values.
            final String value;
            try {
                value = reference.configurationKey().startsWith(PRIVATE_FILE)
                        ? readPrivateFile(reference.configurationKey())
                        : values.apply(reference.configurationKey()).orElseThrow();
            } catch (final RuntimeException | IOException unavailable) {
                throw new SecurityException("Worker credential value unavailable");
            }
            require(!value.isEmpty() && value.length() <= 16384 && !value.contains("\0"));
            try {
                register.accept(value); // protect durable content even for nonstandard/broad credential formats
            } catch (final RuntimeException unavailable) {
                throw new SecurityException("Worker credential inventory unavailable");
            }
            return value;
        };
    }

    private String resolveVault(
            final String modelRef,
            final String policy,
            final List<SandboxCredentialGrant> retained,
            final SandboxCredentialGrant requested,
            final Reference reference) {
        try {
            final var source = vault.get();
            final var name = TaskSecretReferences.name(reference.configurationKey());
            final var revision = vaultRevision(source, name);
            require(requested.equals(grant(requested.reference(), reference, modelRef, revision)));
            final var result = new String[1];
            source.authorizedUse((selected, incarnation) -> {
                        // No vault reentry: use() independently checks the incarnation under its lock.
                        require(name.equals(selected) && revision.equals(incarnation));
                        checkPolicy(policy, retained);
                        require(requested.equals(grant(
                                requested.reference(),
                                references.get().get(requested.reference()),
                                modelRef,
                                incarnation)));
                    })
                    .use(name, revision, chars -> {
                        final var value = new String(chars);
                        require(!value.isEmpty() && value.length() <= 16384 && !value.contains("\0"));
                        register.accept(value);
                        result[0] = value;
                    });
            require(result[0] != null);
            return result[0];
        } catch (final RuntimeException unavailable) {
            throw new SecurityException("Worker vault credential unavailable or changed");
        }
    }

    private SandboxCredentialGrant grant(final String id, final Reference reference, final String modelRef) {
        validate(reference, modelRef);
        final String revision;
        try {
            revision = TaskSecretReferences.isReference(reference.configurationKey())
                    ? vaultRevision(vault.get(), TaskSecretReferences.name(reference.configurationKey()))
                    : null;
        } catch (final RuntimeException unavailable) {
            throw new SecurityException("Worker vault credential unavailable or changed");
        }
        return grant(id, reference, modelRef, revision);
    }

    private static String vaultRevision(final Pkcs12Vault source, final String name) {
        return source.management().list().entries().stream()
                .filter(entry -> name.equals(entry.name()))
                .map(Pkcs12Vault.Entry::revision)
                .findFirst()
                .orElseThrow(() -> new SecurityException("Worker vault credential unavailable"));
    }

    private static void validate(final Reference reference, final String modelRef) {
        require(reference != null
                && reference.enabled()
                && (("local-trust".equals(reference.trustMode()) && reference.allowOutputDisclosure())
                        || (HttpsRead.CONTRACT.equals(reference.trustMode())
                                && !reference.allowOutputDisclosure()
                                && reference.exactArgv() == null
                                && reference.readUrl() != null))
                && modelRef != null
                && reference.allowedModelRefs().contains(modelRef)
                && reference.configurationKey() != null
                && (KEY.matcher(reference.configurationKey()).matches()
                        || TaskSecretReferences.isReference(reference.configurationKey())
                        || privateFileReference(reference.configurationKey())));
    }

    private SandboxCredentialGrant grant(
            final String id, final Reference reference, final String modelRef, final String vaultRevision) {
        validate(reference, modelRef);
        require(TaskSecretReferences.isReference(reference.configurationKey()) == (vaultRevision != null));
        try {
            final var metadata = vaultRevision == null
                    ? mapper.toString(reference)
                    : mapper.toString(List.of(reference, vaultRevision));
            final var fingerprint = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(metadata.getBytes(StandardCharsets.UTF_8)));
            return new SandboxCredentialGrant(
                    id, reference.revision(), fingerprint, reference.environment(), reference.exactArgv());
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean privateFileReference(final String key) {
        if (!key.startsWith(PRIVATE_FILE)) {
            return false;
        }
        final var path = Path.of(key.substring(PRIVATE_FILE.length()));
        return path.isAbsolute() && path.equals(path.normalize()) && path.getParent() != null;
    }

    private static String readPrivateFile(final String key) throws IOException {
        final var path = Path.of(key.substring(PRIVATE_FILE.length()));
        // The source stays outside command-visible workspace/scratch. Never copy it into a pin or launch packet.
        final var parent = ServiceAdmissionGate.privatePath(path.getParent(), true);
        final var before = ServiceAdmissionGate.privatePath(path, false);
        require(before.isRegularFile() && before.size() <= 16384);
        final byte[] bytes;
        try (final var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(16385);
        }
        require(bytes.length <= 16384
                && before.fileKey()
                        .equals(ServiceAdmissionGate.privatePath(path, false).fileKey())
                && parent.fileKey()
                        .equals(ServiceAdmissionGate.privatePath(path.getParent(), true)
                                .fileKey()));
        return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static void require(final boolean allowed) {
        if (!allowed) {
            throw new SecurityException("Worker credential grant unavailable or changed");
        }
    }

    /** Explicit acknowledgment: command code can use the full credential and disclose it via output.
     * Network/filesystem denies still apply, but do not attenuate a broad token's remote authority.
     * Legacy sources require owner revision changes on rotation. Vault entry revisions are bound automatically.
     * This is the credentialReferences boundary, not arbitrary TaskDefinition.environment interpolation.
     * Fingerprints bind metadata only, never secret material or masked previews.
     */
    @JsonModel
    public record Reference(
            @Property(
                    documentation =
                            "Owner revision of this credential reference. Change it when rotating a non-vault credential.")
            String revision,

            @Property(
                    documentation =
                            "Configuration key, named vault secret reference, or private file reference used to resolve the credential; never the secret value.")
            String configurationKey,

            @Property(documentation = "Command environment variable name into which the credential is injected.")
            String environment,

            @Property(
                    documentation =
                            "local-trust for command access, or https-read for controller-only HTTPS GET without executing the command.")
            String trustMode,

            @Property(documentation = "Whether this credential reference is eligible for use by authorized tasks.")
            boolean enabled,

            @Property(
                    documentation =
                            "Required acknowledgment that a command can disclose the full credential in its output.")
            boolean allowOutputDisclosure,

            @Property(documentation = "Exact model references allowed on worker runs using this credential.")
            List<String> allowedModelRefs,

            @Property(
                    documentation =
                            "Optional exact argument vector for a direct, shell-free launch in a read-only task workspace.")
            List<String> exactArgv,

            @Property(documentation = "Exact owner-approved safe HTTPS GET URL for https-read. Never include a secret.")
            String readUrl) {
        public Reference(
                final String revision,
                final String configurationKey,
                final String environment,
                final String trustMode,
                final boolean enabled,
                final boolean allowOutputDisclosure,
                final List<String> allowedModelRefs,
                final List<String> exactArgv) {
            this(
                    revision,
                    configurationKey,
                    environment,
                    trustMode,
                    enabled,
                    allowOutputDisclosure,
                    allowedModelRefs,
                    exactArgv,
                    null);
        }

        public Reference(
                final String revision,
                final String configurationKey,
                final String environment,
                final String trustMode,
                final boolean enabled,
                final boolean allowOutputDisclosure,
                final List<String> allowedModelRefs) {
            this(
                    revision,
                    configurationKey,
                    environment,
                    trustMode,
                    enabled,
                    allowOutputDisclosure,
                    allowedModelRefs,
                    null);
        }

        public Reference {
            allowedModelRefs = allowedModelRefs == null ? List.of() : List.copyOf(allowedModelRefs);
            exactArgv = SandboxCredentialGrant.validateExactArgv(exactArgv);
        }
    }
}
