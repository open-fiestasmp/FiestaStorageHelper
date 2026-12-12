package org.openfiesta.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class UnixJsonClientTest {
    @TempDir
    Path tempDir;

    @Test
    void sendsOneJsonLineAndReadsOneBoundedResponse() throws Exception {
        JsonObject response = exchange("{\"v\":1,\"ok\":true,\"message\":\"ready\"}\n");
        assertEquals(true, response.get("ok").getAsBoolean());
        assertEquals("ready", response.get("message").getAsString());
    }

    @Test
    void rejectsUnsupportedProtocolVersion() throws Exception {
        Path socketPath = tempDir.resolve("bad-version.sock");
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socketPath));
            AtomicReference<String> received = new AtomicReference<>();
            Thread serverThread = new Thread(() -> serveOne(server, "{\"v\":2,\"ok\":true}\n", received));
            serverThread.start();
            JsonObject request = new JsonObject();
            request.addProperty("op", "status");
            assertThrows(IOException.class, () -> new UnixJsonClient(socketPath, Duration.ofSeconds(2)).request(request));
            serverThread.join(2000);
            assertEquals("{\"op\":\"status\",\"v\":1}", received.get());
        }
    }

    private JsonObject exchange(String responseText) throws Exception {
        Path socketPath = tempDir.resolve("helper.sock");
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socketPath));
            AtomicReference<String> received = new AtomicReference<>();
            Thread serverThread = new Thread(() -> serveOne(server, responseText, received));
            serverThread.start();

            JsonObject request = new JsonObject();
            request.addProperty("op", "status");
            JsonObject response = new UnixJsonClient(socketPath, Duration.ofSeconds(2)).request(request);

            serverThread.join(2000);
            assertEquals("{\"op\":\"status\",\"v\":1}", received.get());
            return response;
        }
    }

    private static void serveOne(ServerSocketChannel server, String responseText, AtomicReference<String> received) {
        try (SocketChannel channel = server.accept();
             BufferedReader reader = new BufferedReader(java.nio.channels.Channels.newReader(channel, StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(java.nio.channels.Channels.newWriter(channel, StandardCharsets.UTF_8))) {
            received.set(reader.readLine());
            writer.write(responseText);
            writer.flush();
        } catch (IOException exception) {
            throw new AssertionError(exception);
        }
    }
}
