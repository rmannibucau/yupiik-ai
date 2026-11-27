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
package io.yupiik.ia.agent.core.codegraph.spawn;

import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;

/** Child fixture that optionally fills both pipes, then stays alive with its result file still open. */
public final class SpawnedParserLifecycleMain {
    private SpawnedParserLifecycleMain() {}

    public static void main(final String[] args) throws Exception {
        final var output = Path.of(args[0]);
        final var port = Integer.parseInt(Path.of(args[1]).getFileName().toString());
        try (final var socket = new Socket(InetAddress.getLoopbackAddress(), port);
                final var control = new DataOutputStream(socket.getOutputStream());
                final var result = Files.newOutputStream(output);
                // Raw descriptors deliberately exercise the child process pipes, not application DI output.
                final var stdout = new FileOutputStream(FileDescriptor.out);
                final var stderr = new FileOutputStream(FileDescriptor.err)) {
            control.writeLong(ProcessHandle.current().pid());
            control.writeUTF(output.toString());
            control.flush();
            if (socket.getInputStream().read() != 0) {
                final var noise = new byte[256 * 1024];
                stdout.write(noise);
                stderr.write(noise);
            }
            result.write(1);
            control.writeBoolean(true);
            control.flush();
            socket.getInputStream().read();
            // A surviving interrupted child could recreate the file after the parent has deleted it.
            Files.writeString(output, "child survived");
        }
    }
}
