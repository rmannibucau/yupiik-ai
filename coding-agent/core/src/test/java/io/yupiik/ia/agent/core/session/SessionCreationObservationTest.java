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
package io.yupiik.ia.agent.core.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.testing.TestJsonMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestJsonMapper.class)
@FusionSupport(modules = SessionCreationObservationTest.Module.class)
class SessionCreationObservationTest {
    @TempDir
    private static Path storage;

    @Test
    void allocationEmitsOnceButLoadingAnExistingSessionDoesNot(
            @Fusion final CodingAgentConfiguration configuration, final JsonMapper mapper) {
        final var events = new ArrayList<Object>();
        final var store = new FileSessionStore(configuration, mapper, Clock.systemUTC());
        store.onStart(null, new EventSender(events::add));
        final var ordinary = store.create();
        final var owned = store.createOwned();
        assertNotEquals(ordinary, owned);
        assertEquals(new SessionCreated(ordinary), events.getFirst());
        assertEquals(new SessionCreated(owned), events.getLast());
        assertEquals(2, events.size());
        store.load(ordinary);
        store.load(owned);
        assertEquals(2, events.size());
        assertFalse(events.toString().contains(storage.toString()));
    }

    public static class Module extends ConfigurationTestModule {
        public Module() {
            super(Map.of("yca.storageHome", storage.toString(), "yca.sessions.startupCleanup", "false"));
        }
    }
}
