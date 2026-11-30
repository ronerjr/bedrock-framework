package com.bedrock.example;

import com.bedrock.jdbc.BedrockJdbc;
import com.bedrock.jdbc.ConnectionPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** Tests for the opt-in connection pool, run against a real SQLite file. */
class ConnectionPoolTest {

    @TempDir
    Path tempDir;

    private String url() {
        return "jdbc:sqlite:" + tempDir.resolve("pool.db").toAbsolutePath();
    }

    @Test
    void concurrentQueriesReuseASmallSetOfConnections() throws Exception {
        try (BedrockJdbc db = BedrockJdbc.pooled(url(), 3)) {
            db.execute("CREATE TABLE IF NOT EXISTS t (n INTEGER)");
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 200; i++) {
                    final int n = i;
                    results.add(pool.submit((Callable<Integer>) () -> {
                        db.update("INSERT INTO t (n) VALUES (?)", n);
                        return db.queryForObject("SELECT COUNT(*) FROM t", rs -> rs.getInt(1)).orElseThrow();
                    }));
                }
                for (Future<Integer> f : results) {
                    f.get();
                }
            } finally {
                pool.shutdown();
            }
            Integer total = db.queryForObject("SELECT COUNT(*) FROM t", rs -> rs.getInt(1)).orElseThrow();
            assertEquals(200, total);
        }
    }

    @Test
    void poolNeverOpensMoreConnectionsThanItsSize() throws Exception {
        ConnectionPool pool = new ConnectionPool(url(), null, null, 2);
        try {
            ExecutorService exec = Executors.newFixedThreadPool(6);
            try {
                List<Future<?>> work = new ArrayList<>();
                for (int i = 0; i < 60; i++) {
                    work.add(exec.submit(() -> {
                        try (Connection c = pool.getConnection()) {
                            c.createStatement().execute("SELECT 1");
                        }
                        return null;
                    }));
                }
                for (Future<?> f : work) {
                    f.get();
                }
            } finally {
                exec.shutdown();
            }
            assertTrue(pool.openedCount() <= 2, "opened " + pool.openedCount() + " connections for a pool of 2");
            assertTrue(pool.idleCount() <= 2);
        } finally {
            pool.close();
        }
    }

    @Test
    void exhaustedPoolTimesOutInsteadOfBlockingForever() throws Exception {
        ConnectionPool pool = new ConnectionPool(url(), null, null, 1);
        try {
            Connection held = pool.getConnection();
            long start = System.nanoTime();
            SQLException ex = assertThrows(SQLException.class, pool::getConnection);
            long seconds = (System.nanoTime() - start) / 1_000_000_000L;
            assertTrue(ex.getMessage().contains("Timed out"), ex.getMessage());
            assertTrue(seconds >= 4 && seconds < 15, "waited " + seconds + " s");
            held.close();
        } finally {
            pool.close();
        }
    }

    @Test
    void closingTwiceDoesNotReleaseAPermitTwice() throws Exception {
        ConnectionPool pool = new ConnectionPool(url(), null, null, 1);
        try {
            Connection first = pool.getConnection();
            first.close();
            first.close(); // second close must be a no-op
            Connection second = pool.getConnection();
            assertNotNull(second);
            // A second concurrent borrow must still wait, because only one permit exists
            assertThrows(SQLException.class, pool::getConnection);
            second.close();
        } finally {
            pool.close();
        }
    }

    @Test
    void closedPoolRefusesNewWork() throws Exception {
        ConnectionPool pool = new ConnectionPool(url(), null, null, 2);
        pool.getConnection().close();
        pool.close();
        assertThrows(SQLException.class, pool::getConnection);
    }

    @Test
    void defaultBedrockJdbcStillOpensPerOperation() {
        // Unchanged behaviour: BedrockJdbc.of(url) has no pool and no resources to release
        BedrockJdbc db = BedrockJdbc.of(url());
        db.execute("CREATE TABLE IF NOT EXISTS plain (x INTEGER)");
        db.close(); // harmless for non-pooled instances
    }
}
