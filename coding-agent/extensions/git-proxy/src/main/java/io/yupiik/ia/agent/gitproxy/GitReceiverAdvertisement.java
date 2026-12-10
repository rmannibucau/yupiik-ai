/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.gitproxy;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict, local-only parsing of an already bounded, owned smart-HTTP receive-pack advertisement.
 * This is not a network client, authenticated source, base provenance, dispatch grant, or CAS proof.
 * The controller must independently establish the destination/source and freshness of these bytes.
 * Unsupported representations fail closed rather than negotiating new authority.
 */
public final class GitReceiverAdvertisement {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_REFS = 4096;
    private static final Pattern OBJECT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern REF = Pattern.compile("refs/(heads|tags)/[A-Za-z0-9_][A-Za-z0-9_./-]{0,239}");
    private static final Pattern CAPABILITY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._=+:/-]{0,255}");
    private static final Pattern SPACE = Pattern.compile(" ");
    private static final Pattern SLASH = Pattern.compile("/");
    private final Map<String, String> refs;
    private final Set<String> capabilities;
    private final String digest;

    private GitReceiverAdvertisement(
            final Map<String, String> refs, final Set<String> capabilities, final String digest) {
        this.refs = Map.copyOf(refs);
        this.capabilities = Set.copyOf(capabilities);
        this.digest = digest;
    }

    public String digest() {
        return digest;
    }

    /** One exact existing branch selected by trusted owner policy, never a worker refspec. */
    public String head(final String exactRef) throws IOException {
        final var head = refs.get(exactRef);
        requireHead(exactRef, head);
        return head;
    }

    /** Required features only; unselected advertised capabilities are never implicitly requested. */
    public void requireHead(final String exactRef, final String expectedObject) throws IOException {
        if (exactRef == null
                || expectedObject == null
                || !expectedObject.equals(refs.get(exactRef))
                || !capabilities.contains("report-status")
                || !capabilities.contains("object-format=sha1")) {
            throw denied();
        }
    }

    /** Classic smart-HTTP service preamble, bounded refs, one first-ref capability list, flush and EOF. */
    public static GitReceiverAdvertisement parse(final byte[] body) throws IOException {
        if (body == null || body.length == 0 || body.length > MAX_BYTES) {
            throw denied();
        }
        final var bytes = body.clone();
        final var refs = new LinkedHashMap<String, String>();
        final var capabilities = new HashSet<String>();
        try (final var input = new ByteArrayInputStream(bytes)) {
            if (!"# service=git-receive-pack\n".equals(packet(input)) || !"".equals(packet(input))) {
                throw denied();
            }
            while (true) {
                var line = packet(input);
                if (line.isEmpty()) {
                    if (refs.isEmpty() || input.read() != -1) {
                        throw denied();
                    }
                    break;
                }
                if (line.endsWith("\n")) {
                    line = line.substring(0, line.length() - 1);
                }
                final var nul = line.indexOf('\0');
                if (refs.isEmpty()) {
                    if (nul < 0 || nul != line.lastIndexOf('\0')) {
                        throw denied();
                    }
                    final var names = new HashSet<String>();
                    for (final var token : SPACE.split(line.substring(nul + 1), -1)) {
                        if (!CAPABILITY.matcher(token).matches()) {
                            throw denied();
                        }
                        final var equals = token.indexOf('=');
                        final var name = equals < 0 ? token : token.substring(0, equals);
                        if (!names.add(name) || !capabilities.add(token)) {
                            throw denied();
                        }
                    }
                    line = line.substring(0, nul);
                } else if (nul >= 0) {
                    throw denied();
                }
                if (line.length() < 42 || line.charAt(40) != ' ') {
                    throw denied();
                }
                final var object = line.substring(0, 40);
                final var ref = line.substring(41);
                if (!OBJECT.matcher(object).matches()
                        || object.equals("0".repeat(40))
                        || !validRef(ref)
                        || refs.size() >= MAX_REFS
                        || refs.putIfAbsent(ref, object) != null) {
                    throw denied();
                }
            }
        }
        final var result = new GitReceiverAdvertisement(refs, capabilities, sha256(bytes));
        if (!capabilities.contains("report-status") || !capabilities.contains("object-format=sha1")) {
            throw denied();
        }
        return result;
    }

    private static boolean validRef(final String ref) {
        if (!REF.matcher(ref).matches()
                || ref.contains("..")
                || ref.contains("//")
                || ref.endsWith("/")
                || ref.endsWith(".")) {
            return false;
        }
        for (final var component : SLASH.split(ref)) {
            if (component.startsWith(".") || component.endsWith(".lock")) {
                return false;
            }
        }
        return true;
    }

    private static String packet(final ByteArrayInputStream input) throws IOException {
        final var header = input.readNBytes(4);
        if (header.length != 4) {
            throw denied();
        }
        int length = 0;
        for (final var value : header) {
            final int digit;
            if (value >= '0' && value <= '9') {
                digit = value - '0';
            } else if (value >= 'a' && value <= 'f') {
                digit = value - 'a' + 10;
            } else {
                throw denied();
            }
            length = (length << 4) | digit;
        }
        if (length == 0) {
            return "";
        }
        if (length < 5 || length > 65520) {
            throw denied();
        }
        final var payload = input.readNBytes(length - 4);
        if (payload.length != length - 4) {
            throw denied();
        }
        for (final var value : payload) {
            if (value < 0 || value == 127 || value > 0 && value < 32 && value != '\n') {
                throw denied();
            }
        }
        return new String(payload, US_ASCII);
    }

    private static String sha256(final byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException("Required SHA-256 unavailable", error);
        }
    }

    private static IOException denied() {
        return new IOException("Compatible exact Git receiver observation unavailable");
    }
}
