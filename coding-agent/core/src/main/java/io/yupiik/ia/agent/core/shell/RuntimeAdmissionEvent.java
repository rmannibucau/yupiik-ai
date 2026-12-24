/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell;

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;

/** Before any runtime resources are acquired, an embedding application may reject admission. */
public record RuntimeAdmissionEvent(CodingAgentConfiguration configuration, String sessionId) {}
