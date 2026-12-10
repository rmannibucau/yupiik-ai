/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Structural post-state evidence, NOT authenticated remote provenance or permission to settle a run.
 * The controller must obtain the advertisement and raw commit independently from the authenticated,
 * authorized repository after the attempted dispatch; a report-status or worker-provided blob is
 * never that independent source. This helper performs no network, writes, retries or accounting.
 * SHA-1 object identity has the same assumptions as the validated SHA-1-only candidate pipeline.
 */
public final class GitPublicationObservation {
    private static final Pattern OBJECT = Pattern.compile("[a-f0-9]{40}");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private final String ref;
    private final String commit;
    private final String tree;
    private final String requestDigest;
    private final String advertisementDigest;
    private final String commitDigest;

    private GitPublicationObservation(
            final String ref,
            final String commit,
            final String tree,
            final String requestDigest,
            final GitReceiverAdvertisement advertisement,
            final byte[] commitBytes) {
        this.ref = ref;
        this.commit = commit;
        this.tree = tree;
        this.requestDigest = requestDigest;
        this.advertisementDigest = advertisement.digest();
        this.commitDigest = HexFormat.of().formatHex(digest("SHA-256").digest(commitBytes));
    }

    /**
     * Verifies the independently obtained ref and raw commit against the privately validated request.
     * Raw commit content excludes the loose-object type/length header. This narrow profile limits it
     * to 64 KiB. No tree bytes are inferred from an acknowledgment or from the advertised ref alone.
     */
    public static GitPublicationObservation verify(
            final GitPublicationProtocol.Request request,
            final GitReceiverAdvertisement advertisement,
            final byte[] rawCommit)
            throws IOException {
        Objects.requireNonNull(request, "request");
        return verify(
                request.ref(),
                request.outbound().candidate().candidate(),
                request.outbound().candidate().candidateTree(),
                request.bodyDigest(),
                advertisement,
                rawCommit);
    }

    /** Restart reconciliation from an exact durable intent; still structural, never source authority. */
    public static GitPublicationObservation verify(
            final String ref,
            final String commit,
            final String tree,
            final String requestDigest,
            final GitReceiverAdvertisement advertisement,
            final byte[] rawCommit)
            throws IOException {
        if (ref == null
                || !ref.startsWith("refs/heads/")
                || commit == null
                || tree == null
                || requestDigest == null
                || !OBJECT.matcher(commit).matches()
                || !OBJECT.matcher(tree).matches()
                || !DIGEST.matcher(requestDigest).matches()) {
            throw denied();
        }
        Objects.requireNonNull(advertisement, "advertisement");
        if (rawCommit == null || rawCommit.length < 46 || rawCommit.length > 65536) {
            throw denied();
        }
        final var bytes = rawCommit.clone();
        advertisement.requireHead(ref, commit);
        final var expectedTree = ("tree " + tree + '\n').getBytes(US_ASCII);
        for (int i = 0; i < expectedTree.length; i++) {
            if (bytes[i] != expectedTree[i]) {
                throw denied();
            }
        }
        final var hash = digest("SHA-1");
        hash.update(("commit " + bytes.length + '\0').getBytes(US_ASCII));
        if (!HexFormat.of().formatHex(hash.digest(bytes)).equals(commit)) {
            throw denied();
        }
        return new GitPublicationObservation(ref, commit, tree, requestDigest, advertisement, bytes);
    }

    public String ref() {
        return ref;
    }

    public String commit() {
        return commit;
    }

    public String tree() {
        return tree;
    }

    public String requestDigest() {
        return requestDigest;
    }

    public String advertisementDigest() {
        return advertisementDigest;
    }

    public String commitDigest() {
        return commitDigest;
    }

    private static MessageDigest digest(final String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (final NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Required Git digest unavailable", failure);
        }
    }

    private static IOException denied() {
        return new IOException("Exact post-publication commit observation unavailable; reconcile independently");
    }
}
