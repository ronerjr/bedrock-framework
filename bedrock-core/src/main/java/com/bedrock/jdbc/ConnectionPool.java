package com.bedrock.jdbc;

import com.bedrock.core.BedrockLogger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 🎓 BEDROCK TUTORIAL: A Connection Pool in about 100 Lines
 *
 * <p>Opening a database connection is expensive: a TCP handshake, authentication, and session
 * setup. A pool keeps a bounded set of open connections and lends them out. This class shows the
 * three ideas behind every production pool:</p>
 * <ol>
 *   <li><b>Bounded size.</b> A {@link Semaphore} with {@code maxSize} permits. A caller that
 *       arrives when all permits are taken waits, and gives up after a timeout.</li>
 *   <li><b>Reuse.</b> Closing a borrowed connection returns it to the idle queue instead of
 *       closing it. A {@link Proxy} intercepts {@code close()} to make this transparent.</li>
 *   <li><b>Validation on reuse.</b> A connection the database has dropped is discarded, and a
 *       fresh one is opened in its place.</li>
 * </ol>
 *
 * <p>Use it through {@link BedrockJdbc#pooled(String, int)}. The default {@link BedrockJdbc#of(String)}
 * deliberately keeps one connection per operation, so the lifecycle stays visible.</p>
 */
public final class ConnectionPool implements ConnectionProvider, AutoCloseable {

    private static final long ACQUIRE_TIMEOUT_SECONDS = 5;

    private final String jdbcUrl;
    private final String user;
    private final String password;
    private final int maxSize;
    private final Semaphore permits;
    private final BlockingQueue<Connection> idle = new LinkedBlockingQueue<>();
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ConnectionPool(String jdbcUrl, String user, String password, int maxSize) {
        if (maxSize < 1) {
            throw new IllegalArgumentException("Pool size must be at least 1, was " + maxSize);
        }
        this.jdbcUrl = jdbcUrl;
        this.user = user;
        this.password = password;
        this.maxSize = maxSize;
        this.permits = new Semaphore(maxSize, true);
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (closed.get()) {
            throw new SQLException("Connection pool is closed.");
        }
        try {
            if (!permits.tryAcquire(ACQUIRE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new SQLException("Timed out after " + ACQUIRE_TIMEOUT_SECONDS
                        + "s waiting for a connection; all " + maxSize + " are in use.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while waiting for a connection.", e);
        }

        Connection raw = null;
        try {
            // Reuse an idle connection only if the database still considers it usable
            while ((raw = idle.poll()) != null) {
                if (!raw.isClosed() && raw.isValid(2)) {
                    break;
                }
                closeQuietly(raw);
                raw = null;
            }
            if (raw == null) {
                raw = DriverManager.getConnection(jdbcUrl, user, password);
                opened.incrementAndGet();
            }
            return lend(raw);
        } catch (SQLException e) {
            permits.release();
            throw e;
        }
    }

    /** Wraps a physical connection so that {@code close()} returns it to the pool. */
    private Connection lend(Connection raw) {
        AtomicBoolean returned = new AtomicBoolean(false);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                        if (returned.compareAndSet(false, true)) {
                            giveBack(raw);
                        }
                        return null;
                    }
                    try {
                        return method.invoke(raw, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private void giveBack(Connection raw) {
        if (closed.get()) {
            closeQuietly(raw);
        } else {
            idle.offer(raw);
        }
        permits.release();
    }

    /** Number of physical connections this pool has opened over its lifetime. */
    public int openedCount() {
        return opened.get();
    }

    /** Number of idle connections currently waiting in the pool. */
    public int idleCount() {
        return idle.size();
    }

    /** Closes every idle connection. Connections still borrowed are closed when they come back. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Connection raw;
        while ((raw = idle.poll()) != null) {
            closeQuietly(raw);
        }
        BedrockLogger.info("JDBC", "Connection pool closed (" + opened.get() + " connections opened in total).");
    }

    private static void closeQuietly(Connection raw) {
        try {
            raw.close();
        } catch (SQLException ignore) {
        }
    }
}
