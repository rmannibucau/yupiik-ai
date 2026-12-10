/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.knowledge;

import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.util.List;
import java.util.Set;

/** Current-format fixtures, including intentional copies without dependency edges. */
public final class KnowledgePublicationTestSupport {
    private KnowledgePublicationTestSupport() {}

    public static BestieJournal.Entry publish(
            final KnowledgeRecords records,
            final String transaction,
            final String entity,
            final BestieKnowledgeService.Publication publication,
            final Set<String> parents) {
        final var digest = records.fingerprint(publication);
        for (final var document : publication.documents()) {
            records.commit(
                    KnowledgeCatalog.claimDigest(transaction + ":origin:" + document.id()),
                    records.revision(),
                    "canonical-origin",
                    document.id(),
                    digest);
        }
        manifest(
                records,
                transaction,
                digest,
                publication.documents().stream()
                        .map(BestieKnowledgeService.Document::id)
                        .sorted()
                        .toList());
        return records.commitDependent(
                transaction, records.revision(), "canonical-publication", entity, publication, parents);
    }

    public static void manifest(
            final KnowledgeRecords records, final String transaction, final String digest, final List<String> ids) {
        records.commit(
                KnowledgeCatalog.claimDigest(transaction + ":manifest"),
                records.revision(),
                "canonical-publication-manifest",
                digest,
                new BestieKnowledgeService.PublicationManifest(digest, ids));
    }
}
