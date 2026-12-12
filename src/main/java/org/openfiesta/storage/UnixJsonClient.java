package org.openfiesta.storage;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Iterator;

final class UnixJsonClient {
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private final Path socketPath;
    private final Duration timeout;

    UnixJsonClient(Path socketPath, Duration timeout) {
        this.socketPath = socketPath;
        this.timeout = timeout;
    }

    JsonObject request(JsonObject request) throws IOException {
        JsonObject frame = request.deepCopy();
        frame.addProperty("v", 1);
        byte[] bytes = (frame + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new IOException("storage helper request exceeds the size limit");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        try (Selector selector = Selector.open();
             SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.configureBlocking(false);
            SelectionKey key = channel.register(selector, SelectionKey.OP_CONNECT);
            if (!channel.connect(UnixDomainSocketAddress.of(socketPath))) {
                await(selector, key, SelectionKey.OP_CONNECT, deadline);
                if (!channel.finishConnect()) {
                    throw new IOException("storage daemon did not accept the local connection");
                }
            }

            ByteBuffer output = ByteBuffer.wrap(bytes);
            while (output.hasRemaining()) {
                if (channel.write(output) == 0) {
                    await(selector, key, SelectionKey.OP_WRITE, deadline);
                }
            }

            key.interestOps(SelectionKey.OP_READ);
            ByteBuffer input = ByteBuffer.allocate(4096);
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            while (response.size() <= MAX_RESPONSE_BYTES) {
                await(selector, key, SelectionKey.OP_READ, deadline);
                input.clear();
                int count = channel.read(input);
                if (count < 0) {
                    throw new IOException("storage daemon closed the response early");
                }
                if (count == 0) {
                    continue;
                }
                input.flip();
                while (input.hasRemaining()) {
                    byte value = input.get();
                    if (value == '\n') {
                        JsonObject parsed = parse(response.toByteArray());
                        try {
                            if (!parsed.has("v") || parsed.get("v").getAsInt() != 1) {
                                throw new IOException("storage daemon returned an unsupported protocol version");
                            }
                        } catch (RuntimeException exception) {
                            throw new IOException("storage daemon returned an invalid protocol version", exception);
                        }
                        return parsed;
                    }
                    response.write(value);
                    if (response.size() > MAX_RESPONSE_BYTES) {
                        throw new IOException("storage daemon response exceeds the size limit");
                    }
                }
            }
            throw new IOException("storage daemon response exceeds the size limit");
        }
    }

    private static JsonObject parse(byte[] bytes) throws IOException {
        try {
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException exception) {
            throw new IOException("storage daemon returned invalid JSON", exception);
        }
    }

    private static void await(Selector selector, SelectionKey key, int operation, long deadline) throws IOException {
        key.interestOps(operation);
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("storage daemon request timed out");
            }
            long waitMillis = Math.max(1, Math.min(1000, remaining / 1_000_000));
            if (selector.select(waitMillis) == 0) {
                continue;
            }
            Iterator<SelectionKey> selected = selector.selectedKeys().iterator();
            while (selected.hasNext()) {
                SelectionKey ready = selected.next();
                selected.remove();
                if (ready == key && ready.isValid() && (ready.readyOps() & operation) != 0) {
                    return;
                }
            }
        }
    }
}
