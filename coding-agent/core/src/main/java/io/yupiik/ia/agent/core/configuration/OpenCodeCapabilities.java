/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.core.configuration;

import io.yupiik.fusion.framework.build.api.configuration.Property;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.util.List;

@JsonModel
public record OpenCodeCapabilities(
        @Property(
                documentation =
                        "Ordered TLS 1.3 cipher suite names for OpenCode free inference. If unset, uses the transport's built-in"
                                + " list. TLS 1.2 is not supported.")
        List<String> cipherSuites) {
    public OpenCodeCapabilities {
        cipherSuites = cipherSuites == null ? null : List.copyOf(cipherSuites);
    }
}
