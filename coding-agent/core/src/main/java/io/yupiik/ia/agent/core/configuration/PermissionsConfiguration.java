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
public record PermissionsConfiguration(
        @Property(
                defaultValue = "io.yupiik.ia.agent.core.configuration.PermissionMode.ASK",
                documentation =
                        "Default tool approval policy. `ask` asks for approval; `auto_edit` allows edits but still asks for shell "
                                + "commands. `yolo` (alias `all`) skips approvals but keeps configured denies and sandbox restrictions. "
                                + "`full_yolo` also disables those protections and is not recommended.")
        PermissionMode mode,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Tool names and shell command patterns to allow without approval, such as `read,grep`. Defaults to no extra "
                                + "allowances. For shell commands, patterns can use plain or `bash:`-prefixed forms, and every segment must match "
                                + "for this list to allow a compound command.")
        List<String> allow,

        @Property(
                defaultValue = "java.util.List.of()",
                documentation =
                        "Tool names and shell command patterns to deny. Defaults to no extra denies. For shell commands each segment is "
                                + "checked against both plain and `bash:`-prefixed forms; a matching deny blocks the command.")
        List<String> deny,

        @Property(
                documentation =
                        "Rules that allow recognized shell commands without approval in specific agent modes. Match command prefixes "
                                + "and exclude options that change what an otherwise read-only command does.")
        BashPermissionsConfiguration bash) {

    public boolean isAllowed(final String name) {
        return allow != null && allow.stream().anyMatch(a -> a != null && matches(a, name));
    }

    public boolean isDenied(final String name) {
        return deny != null && deny.stream().anyMatch(d -> d != null && matches(d, name));
    }

    private static boolean matches(final String pattern, final String name) {
        final var p = pattern.strip();
        return p.equals(name) || (p.endsWith("*") && name.startsWith(p.substring(0, p.length() - 1)));
    }
}
