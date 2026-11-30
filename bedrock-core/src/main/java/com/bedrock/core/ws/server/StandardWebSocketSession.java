package com.bedrock.core.ws.server;

import com.bedrock.core.BedrockLogger;
import com.bedrock.core.ws.protocol.WebSocketCloseStatus;
import com.bedrock.core.ws.protocol.WebSocketFrameWriter;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Default {@link BedrockWebSocketSession} implementation.
 *
 * <p><b>Outbound flow control.</b> {@code send} never touches the network. Each frame is placed in a
 * bounded per-session queue, and a dedicated virtual thread drains it to the socket. Without this,
 * one client that stops reading would block the thread that broadcasts to everybody. If a client
 * falls more than {@link #OUTBOUND_CAPACITY} frames behind, the session is closed as a slow consumer.</p>
 *
 * <p>Frames written directly with {@link #writeRaw(ByteBuffer)} (pongs, echoes, close replies) go
 * straight to the socket under the write lock, so each frame stays atomic.</p>
 */
public class StandardWebSocketSession implements BedrockWebSocketSession {

    /** Maximum frames queued for one client before it is treated as a slow consumer. */
    public static final int OUTBOUND_CAPACITY = 1024;

    /** How long {@link #close(int, String)} waits for queued frames (including the close frame) to flush. */
    private static final long CLOSE_FLUSH_TIMEOUT_MILLIS = 500;

    /** Sentinel placed on the queue to stop the writer thread. */
    private static final byte[] POISON = new byte[0];

    private final String id;
    private final SocketChannel channel;
    private final String path;
    private final SocketAddress remoteAddress;
    private final WebSocketSessionRegistry registry;
    private final Map<String, String> queryParams;
    private final String subprotocol;

    /**
     * ReentrantLock guarantees thread safety without carrier thread pinning in Java 21 Loom.
     */
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>(OUTBOUND_CAPACITY);
    private final CountDownLatch writerFinished = new CountDownLatch(1);

    public StandardWebSocketSession(String id,
                                   SocketChannel channel,
                                   String path,
                                   WebSocketSessionRegistry registry) {
        this(id, channel, path, registry, Collections.emptyMap(), null);
    }

    /**
     * Constructs a new {@code StandardWebSocketSession} with query parameters and subprotocol.
     *
     * @param id          Unique session identifier.
     * @param channel     Underlying Java NIO SocketChannel.
     * @param path        Normalized endpoint URI path.
     * @param registry    Session registry tracking active connections.
     * @param queryParams Parsed query parameters from the HTTP upgrade request URL.
     * @param subprotocol Negotiated subprotocol, or null.
     */
    public StandardWebSocketSession(String id,
                                   SocketChannel channel,
                                   String path,
                                   WebSocketSessionRegistry registry,
                                   Map<String, String> queryParams,
                                   String subprotocol) {
        this.id = Objects.requireNonNull(id, "Session id cannot be null");
        this.channel = Objects.requireNonNull(channel, "SocketChannel cannot be null");
        this.path = Objects.requireNonNull(path, "Path cannot be null");
        this.registry = registry;
        this.queryParams = queryParams != null ? Collections.unmodifiableMap(new ConcurrentHashMap<>(queryParams)) : Collections.emptyMap();
        this.subprotocol = subprotocol;

        SocketAddress addr = null;
        try {
            if (channel.isOpen()) {
                addr = channel.getRemoteAddress();
            }
        } catch (IOException ignore) {
        }
        this.remoteAddress = addr;
        Thread.ofVirtual().name("ws-writer-" + id).start(this::writerLoop);
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public SocketAddress getRemoteAddress() {
        return remoteAddress;
    }

    @Override
    public String getPath() {
        return path;
    }

    @Override
    public Map<String, String> getQueryParams() {
        return queryParams;
    }

    @Override
    public String getQueryParam(String name) {
        if (name == null) return null;
        return queryParams.get(name);
    }

    @Override
    public String getSubprotocol() {
        return subprotocol;
    }

    @Override
    public boolean isOpen() {
        return !closed.get() && channel.isOpen();
    }

    @Override
    public void send(String message) {
        enqueue(WebSocketFrameWriter.createTextFrame(message));
    }

    @Override
    public void send(byte[] data) {
        enqueue(WebSocketFrameWriter.createBinaryFrame(data));
    }

    @Override
    public void sendPing(byte[] applicationData) {
        if (applicationData != null && applicationData.length > 125) {
            throw new IllegalArgumentException("Ping payload cannot exceed 125 bytes");
        }
        enqueue(WebSocketFrameWriter.createPingFrame(applicationData));
    }

    @Override
    public void close() {
        close(WebSocketCloseStatus.NORMAL_CLOSURE_CODE, "Normal closure");
    }

    @Override
    public void close(int statusCode, String reason) {
        WebSocketCloseStatus.validateSendCode(statusCode);
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        byte[] closeFrame = WebSocketFrameWriter.createCloseFrame(statusCode, reason != null ? reason : "");
        // The close frame must be the last thing the client receives: drop anything still queued
        outbound.clear();
        outbound.offer(closeFrame);
        outbound.offer(POISON);
        try {
            writerFinished.await(CLOSE_FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (registry != null) {
                registry.unregister(id);
            }
            closeChannelQuietly();
        }
    }

    @Override
    public void writeRaw(ByteBuffer buffer) throws IOException {
        writeLock.lock();
        try {
            if (!channel.isOpen()) {
                throw new IOException("Cannot write raw buffer: SocketChannel is closed");
            }
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void markClosed() {
        closed.set(true);
        if (registry != null) {
            registry.unregister(id);
        }
        closeChannelQuietly();
    }

    @Override
    public void setAttribute(String name, Object value) {
        if (value == null) {
            attributes.remove(name);
        } else {
            attributes.put(name, value);
        }
    }

    @Override
    public Object getAttribute(String name) {
        return attributes.get(name);
    }

    @Override
    public Object removeAttribute(String name) {
        return attributes.remove(name);
    }

    @Override
    public Map<String, Object> getAttributes() {
        return Collections.unmodifiableMap(attributes);
    }

    /** Queues a frame for the writer thread without blocking on the network. */
    private void enqueue(byte[] frame) {
        if (!isOpen()) {
            throw new IllegalStateException("Cannot send message: WebSocket session is closed (id=" + id + ")");
        }
        if (!outbound.offer(frame)) {
            BedrockLogger.warn("WS-SESSION", "Client " + id + " is not reading fast enough (" + OUTBOUND_CAPACITY
                    + " frames queued); closing it as a slow consumer.");
            markClosed();
            throw new IllegalStateException("Slow consumer: outbound queue is full (id=" + id + ")");
        }
    }

    /** Drains the outbound queue to the socket until the poison pill or a write failure. */
    private void writerLoop() {
        try {
            while (true) {
                byte[] frame = outbound.take();
                if (frame == POISON) {
                    break;
                }
                try {
                    writeRaw(ByteBuffer.wrap(frame));
                } catch (IOException e) {
                    markClosed();
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markClosed();
        } finally {
            writerFinished.countDown();
        }
    }

    private void closeChannelQuietly() {
        try {
            if (channel.isOpen()) {
                channel.close();
            }
        } catch (IOException ignore) {
        }
    }

    @Override
    public String toString() {
        return "StandardWebSocketSession{" +
                "id='" + id + '\'' +
                ", path='" + path + '\'' +
                ", remoteAddress=" + remoteAddress +
                ", open=" + isOpen() +
                '}';
    }
}
