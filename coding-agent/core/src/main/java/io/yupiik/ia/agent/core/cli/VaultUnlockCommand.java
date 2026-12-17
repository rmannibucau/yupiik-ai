/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.cli;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.framework.build.api.cli.Command;
import io.yupiik.fusion.framework.build.api.configuration.RootConfiguration;
import io.yupiik.ia.agent.core.security.SensitiveDataVault;
import java.io.IOException;
import java.io.UncheckedIOException;

@DefaultScoped
@Command(
        name = {"vault", "unlock"},
        description = "Unlock the configured credential vault (may prompt in the OS session; no-op in clear mode).")
public class VaultUnlockCommand implements Runnable {
    private final SensitiveDataVault vault;

    public VaultUnlockCommand(final Options options, final SensitiveDataVault vault) {
        this.vault = vault;
    }

    @RootConfiguration("vault-unlock")
    public record Options() {}

    @Override
    public void run() {
        try {
            vault.unlock();
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot unlock credential vault: " + e.getMessage(), e);
        }
    }
}
