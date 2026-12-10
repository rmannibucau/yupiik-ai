/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations.
 */
package io.yupiik.ia.agent.web;

import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.http.server.api.Request;
import io.yupiik.fusion.http.server.api.Response;
import io.yupiik.fusion.http.server.spi.Endpoint;
import java.util.List;
import java.util.Optional;

/** Distribution-selected server composition. Absent in the ordinary coding distribution.
 * Implementations must be model-free and must not start a coordinator when inspecting UI capabilities.
 * Authentication and method-level capabilities belong to the distribution, not navigation visibility.
 */
public interface WebServerCustomization {
    /** Validate distribution binding restrictions before integrations or listeners are started. */
    default void validate(final WebCommand.WebConf configuration) {}

    /** Additional endpoints, including pairing, are always inside the common dispatcher guard. */
    default List<Endpoint> endpoints() {
        return List.of();
    }

    /** Select exact scheme/host/actual-listener-port browser origin checks. */
    default boolean exactOrigin() {
        return true;
    }

    /** Selected distributions omit query values even on rejected requests. */
    default boolean includeQueryInAccessLog() {
        return false;
    }

    /** Called for every request, before matching endpoints. Return a rejection or null.
     * Implementations must validate authentication for RPC/SSE, including built-in coding methods;
     * contributed RPC methods must additionally enforce their own method capabilities.
     * Never put credentials in URLs or diagnostic messages.
     */
    Response reject(Request request);

    /** Keeps optional bean resolution out of the CLI factory, which erases generic parameters. */
    @DefaultScoped
    class Selection {
        private final Optional<WebServerCustomization> customization;

        public Selection(final Optional<WebServerCustomization> customization) {
            this.customization = customization;
        }

        public Optional<WebServerCustomization> customization() {
            return customization;
        }
    }
}
