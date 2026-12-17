/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.mcp;

import java.io.IOException;

/** A local MCP OAuth storage failure with a message safe to display verbatim. */
public final class McpOAuthStorageException extends IOException {
    private McpOAuthStorageException(final String message) {
        super(message);
    }

    static McpOAuthStorageException vaultUnavailable() {
        return new McpOAuthStorageException(
                "Cannot access the MCP OAuth credential vault. For the OS vault, run 'yca vault unlock' and retry; "
                        + "otherwise check local credential storage permissions.");
    }

    static McpOAuthStorageException refreshLockUnavailable() {
        return new McpOAuthStorageException(
                "Cannot use the MCP OAuth refresh lock. Check that the storage home is writable and owner-controlled "
                        + "and that the mcp-oauth directory and lock file are private and not symlinks.");
    }
}
