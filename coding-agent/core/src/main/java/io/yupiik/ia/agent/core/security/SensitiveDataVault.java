/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.security;

import java.io.IOException;

/** Local persistence for complete credential records, addressed by non-secret logical keys. */
public interface SensitiveDataVault {
    /** Returns the record, or {@code null} only if it does not exist. */
    byte[] read(String key) throws IOException;

    /** Creates or atomically replaces a record. */
    void write(String key, byte[] value) throws IOException;
    /** Writes a record with an optional non-secret display name that does not affect lookup. */
    default void write(final String key, final byte[] value, final String displayName) throws IOException {
        write(key, value);
    }

    /** Returns whether a record was deleted. */
    boolean delete(String key) throws IOException;

    /** Explicitly requests interactive unlock; ordinary storage operations must not prompt. */
    default void unlock() throws IOException {
        throw new IOException("This credential vault does not support desktop unlock");
    }
}
