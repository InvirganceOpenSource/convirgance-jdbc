/*
 * The MIT License
 *
 * Copyright 2026 INVIRGANCE LLC.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package com.invirgance.convirgance.jdbc.pool;

import com.invirgance.convirgance.ConvirganceException;
import com.invirgance.convirgance.jdbc.tracking.TrackedConnection;
import com.invirgance.convirgance.test.jdbc.TestConnection;
import com.invirgance.convirgance.test.jdbc.TestDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ConnectionPool}, using the JDBC test doubles from
 * convirgance-test.
 *
 * @author jbanes
 */
public class ConnectionPoolTest
{
    private TestDatabase database;
    private ConnectionPool pool;

    @BeforeEach
    public void setup()
    {
        database = new TestDatabase();
    }

    @AfterEach
    public void teardown()
    {
        if(pool != null) pool.close();
    }

    @Test
    public void testDefaults() throws SQLException
    {
        pool = ConnectionPool.builder(database).build();

        assertEquals(10, pool.getMaximum());
        assertEquals(0, pool.getMinimum());
        assertEquals(Duration.ofSeconds(30), pool.getConnectionTimeout());
        assertFalse(pool.isLeakDetection());
        assertEquals(5000, pool.getLeakDetectionTimeout().toMillis());
        assertFalse(pool.isReclaimOnLeak());
        assertNull(pool.getLeakListener());
    }

    @Test
    public void testSettingsAreMutable() throws SQLException
    {
        AtomicInteger reports = new AtomicInteger();
        LeakListener listener;

        pool = ConnectionPool.builder(database).maximum(5).minimum(1).build();

        listener = (tracked, trace) -> reports.incrementAndGet();

        pool.setMaximum(10);
        pool.setMinimum(2);
        pool.setConnectionTimeout(Duration.ofSeconds(45));
        pool.setLeakDetection(true);
        pool.setLeakDetectionTimeout(Duration.ofMillis(2500));
        pool.setLeakListener(listener);
        pool.setReclaimOnLeak(true);

        assertEquals(10, pool.getMaximum());
        assertEquals(2, pool.getMinimum());
        assertEquals(Duration.ofSeconds(45), pool.getConnectionTimeout());
        assertTrue(pool.isLeakDetection());
        assertEquals(Duration.ofMillis(2500), pool.getLeakDetectionTimeout());
        assertSame(listener, pool.getLeakListener());
        assertTrue(pool.isReclaimOnLeak());

        pool.setLeakListener(null);

        assertNull(pool.getLeakListener());
    }

    @Test
    public void testInvalidSettingsRejected() throws SQLException
    {
        pool = ConnectionPool.builder(database).maximum(5).minimum(2).build();

        assertThrows(ConvirganceException.class, () -> pool.setMaximum(0));
        assertThrows(ConvirganceException.class, () -> pool.setMaximum(1));
        assertThrows(ConvirganceException.class, () -> pool.setMinimum(-1));
        assertThrows(ConvirganceException.class, () -> pool.setMinimum(6));
        assertThrows(IllegalArgumentException.class, () -> pool.setConnectionTimeout(null));
        assertThrows(ConvirganceException.class, () -> pool.setConnectionTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> pool.setLeakDetectionTimeout(null));
        assertThrows(ConvirganceException.class, () -> pool.setLeakDetectionTimeout(Duration.ZERO));

        assertEquals(5, pool.getMaximum());
        assertEquals(2, pool.getMinimum());
        assertEquals(Duration.ofSeconds(30), pool.getConnectionTimeout());
        assertEquals(5000, pool.getLeakDetectionTimeout().toMillis());
    }

    @Test
    public void testConnectionIsReused() throws SQLException
    {
        Connection first;
        TestConnection rawFirst;
        Connection second;

        pool = ConnectionPool.builder(database).maximum(2).build();

        first = pool.getConnection();
        rawFirst = first.unwrap(TestConnection.class);

        first.close();

        second = pool.getConnection();

        assertSame(rawFirst, second.unwrap(TestConnection.class));
        assertEquals(1, pool.getActiveCount());
        assertEquals(0, pool.getIdleCount());
    }

    @Test
    public void testReuseWorksWithLeakDetection() throws SQLException
    {
        Connection first;
        TestConnection rawFirst;
        Connection second;

        pool = ConnectionPool.builder(database)
                .leakDetection(true)
                .build();

        first = pool.getConnection();
        rawFirst = first.unwrap(TestConnection.class);

        first.close();

        second = pool.getConnection();

        assertSame(rawFirst, second.unwrap(TestConnection.class));
    }

    @Test
    public void testCloseReturnsConnectionToPool() throws SQLException
    {
        Connection connection;
        TestConnection raw;

        pool = ConnectionPool.builder(database).build();

        connection = pool.getConnection();
        raw = connection.unwrap(TestConnection.class);

        assertEquals(1, pool.getActiveCount());
        assertEquals(0, pool.getIdleCount());

        connection.close();

        assertEquals(0, pool.getActiveCount());
        assertEquals(1, pool.getIdleCount());
        assertFalse(raw.isClosed());
    }

    @Test
    public void testDoubleCloseIsIgnored() throws SQLException
    {
        Connection connection;

        pool = ConnectionPool.builder(database).build();

        connection = pool.getConnection();

        connection.close();
        connection.close();

        assertEquals(1, pool.getIdleCount());
        assertEquals(1, pool.getTotalCount());
    }

    @Test
    public void testClosedConnectionIsDiscardedOnReturn() throws SQLException
    {
        Connection borrowed;

        pool = ConnectionPool.builder(database).build();

        borrowed = pool.getConnection();

        borrowed.unwrap(TestConnection.class).close();
        borrowed.close();

        assertEquals(0, pool.getIdleCount());
        assertEquals(0, pool.getTotalCount());
    }

    @Test
    public void testUncommittedTransactionIsRolledBackOnReturn() throws SQLException
    {
        Connection borrowed;
        TestConnection raw;

        pool = ConnectionPool.builder(database).build();

        borrowed = pool.getConnection();
        raw = borrowed.unwrap(TestConnection.class);

        borrowed.setAutoCommit(false);
        borrowed.close();

        assertEquals(1, raw.getRollbackCount());
        assertTrue(raw.getAutoCommit());
    }

    @Test
    public void testMaximumEnforced() throws SQLException
    {
        Connection first;
        Connection second;
        Connection third;

        pool = ConnectionPool.builder(database).maximum(2).build();

        first = pool.getConnection();
        second = pool.getConnection();

        assertThrows(SQLException.class, () -> pool.getConnection());

        first.close();

        third = pool.getConnection();

        assertNotNull(third);
        assertEquals(2, pool.getTotalCount());
    }

    @Test
    public void testMinimumConnectionsAreOpenedImmediately() throws SQLException
    {
        pool = ConnectionPool.builder(database)
                .minimum(3)
                .maximum(5)
                .build();

        assertEquals(3, pool.getIdleCount());
        assertEquals(3, pool.getTotalCount());
    }

    @Test
    public void testMinimumIsReplenished() throws Exception
    {
        Connection first;
        Connection second;
        Connection replacement;

        pool = ConnectionPool.builder(database)
                .minimum(2)
                .maximum(5)
                .build();

        assertEquals(2, pool.getIdleCount());

        first = pool.getConnection();
        second = pool.getConnection();

        first.unwrap(TestConnection.class).close();
        second.unwrap(TestConnection.class).close();

        first.close();
        second.close();

        assertEquals(0, pool.getTotalCount());

        replacement = pool.getConnection();

        assertEquals(1, pool.getTotalCount());

        replacement.close();

        Thread.sleep(1300);

        assertEquals(2, pool.getTotalCount());
        assertEquals(2, pool.getIdleCount());
    }

    @Test
    public void testRaisingMinimumReplenishes() throws Exception
    {
        pool = ConnectionPool.builder(database).maximum(5).build();

        assertEquals(0, pool.getTotalCount());

        pool.setMinimum(2);

        Thread.sleep(1300);

        assertEquals(2, pool.getTotalCount());
        assertEquals(2, pool.getIdleCount());
    }

    @Test
    public void testLoweringMinimumReleasesIdleConnections() throws Exception
    {
        pool = ConnectionPool.builder(database)
                .minimum(2)
                .maximum(5)
                .connectionTimeout(Duration.ofMillis(100))
                .build();

        assertEquals(2, pool.getIdleCount());

        pool.setMinimum(0);

        Thread.sleep(400);

        assertEquals(0, pool.getIdleCount());
    }

    @Test
    public void testIdleConnectionsAreClosedAfterTimeout() throws Exception
    {
        Connection connection;
        TestConnection raw;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .build();

        connection = pool.getConnection();
        raw = connection.unwrap(TestConnection.class);

        connection.close();

        assertEquals(1, pool.getIdleCount());

        Thread.sleep(400);

        assertEquals(0, pool.getIdleCount());
        assertTrue(raw.isClosed());
    }

    @Test
    public void testConnectionTimeoutChangeClosesIdleConnections() throws Exception
    {
        Connection connection;
        TestConnection raw;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofSeconds(30))
                .build();

        connection = pool.getConnection();
        raw = connection.unwrap(TestConnection.class);

        connection.close();

        pool.setConnectionTimeout(Duration.ofMillis(50));

        Thread.sleep(1300);

        assertEquals(0, pool.getIdleCount());
        assertTrue(raw.isClosed());
    }

    @Test
    public void testIdleConnectionsAreRetainedDownToMinimum() throws Exception
    {
        Connection first;
        Connection second;
        TestConnection rawFirst;
        TestConnection rawSecond;

        pool = ConnectionPool.builder(database)
                .minimum(2)
                .maximum(5)
                .connectionTimeout(Duration.ofMillis(100))
                .build();

        assertEquals(2, pool.getIdleCount());

        first = pool.getConnection();
        second = pool.getConnection();
        rawFirst = first.unwrap(TestConnection.class);
        rawSecond = second.unwrap(TestConnection.class);

        first.close();
        second.close();

        assertEquals(2, pool.getIdleCount());

        Thread.sleep(400);

        assertEquals(2, pool.getIdleCount());
        assertFalse(rawFirst.isClosed());
        assertFalse(rawSecond.isClosed());
    }

    @Test
    public void testLeakIsDetected() throws Exception
    {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<TrackedConnection> leaked = new AtomicReference<>();
        Connection borrowed;
        TrackedConnection detected;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .leakListener((tracked, trace) -> {
                    leaked.set(tracked);
                    latch.countDown();
                })
                .build();

        borrowed = pool.getConnection();

        assertTrue(latch.await(2, TimeUnit.SECONDS));

        detected = leaked.get();

        assertNotNull(detected);
        assertTrue(detected.getIdleTime().toMillis() >= 100);
        assertFalse(borrowed.isClosed());
        assertTrue(borrowed.getAutoCommit());
    }

    @Test
    public void testLeakReportIncludesCheckoutCallSite() throws Exception
    {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<StackTraceElement[]> callSite = new AtomicReference<>();
        StackTraceElement[] trace;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .leakListener((tracked, checkout) -> {
                    callSite.set(checkout);
                    latch.countDown();
                })
                .build();

        pool.getConnection();

        assertTrue(latch.await(2, TimeUnit.SECONDS));

        trace = callSite.get();

        assertNotNull(trace);
        assertTrue(trace.length > 0);
        assertEquals("testLeakReportIncludesCheckoutCallSite", trace[0].getMethodName());
        assertEquals(ConnectionPoolTest.class.getName(), trace[0].getClassName());
    }

    @Test
    public void testLeakDetectionCanBeEnabledAtRuntime() throws Exception
    {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicInteger reports = new AtomicInteger();
        Connection early;
        Connection late;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(false)
                .build();

        early = pool.getConnection();

        pool.setLeakDetection(true);
        pool.setLeakDetectionTimeout(Duration.ofMillis(100));
        pool.setLeakListener((tracked, trace) -> {
            reports.incrementAndGet();
            latch.countDown();
        });

        late = pool.getConnection();

        assertTrue(latch.await(2, TimeUnit.SECONDS));

        Thread.sleep(300);

        assertEquals(1, reports.get());
        assertFalse(early.isClosed());
        assertFalse(late.isClosed());
    }

    @Test
    public void testLeakedConnectionIsReclaimed() throws Exception
    {
        CountDownLatch latch = new CountDownLatch(1);
        Connection leaked;
        Connection replacement;
        TestConnection raw;

        pool = ConnectionPool.builder(database)
                .maximum(1)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .reclaimOnLeak(true)
                .leakListener((tracked, trace) -> latch.countDown())
                .build();

        leaked = pool.getConnection();

        raw = leaked.unwrap(TestConnection.class);

        assertThrows(SQLException.class, () -> pool.getConnection());

        assertTrue(latch.await(2, TimeUnit.SECONDS));

        Thread.sleep(300);

        assertTrue(raw.isClosed());
        assertEquals(0, pool.getTotalCount());

        replacement = pool.getConnection();

        assertNotNull(replacement);
        assertEquals(1, pool.getTotalCount());
    }

    @Test
    public void testReclaimedConnectionCloseIsIgnored() throws Exception
    {
        CountDownLatch latch = new CountDownLatch(1);
        Connection leaked;
        Connection replacement;

        pool = ConnectionPool.builder(database)
                .maximum(1)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .reclaimOnLeak(true)
                .leakListener((tracked, trace) -> latch.countDown())
                .build();

        leaked = pool.getConnection();

        assertTrue(latch.await(2, TimeUnit.SECONDS));

        replacement = pool.getConnection();

        assertEquals(1, pool.getTotalCount());

        leaked.close();

        assertEquals(1, pool.getTotalCount());
        assertEquals(1, pool.getActiveCount());
        assertEquals(0, pool.getIdleCount());
    }

    @Test
    public void testReclaimedSlotIsReplenished() throws Exception
    {
        pool = ConnectionPool.builder(database)
                .minimum(2)
                .maximum(5)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .reclaimOnLeak(true)
                .build();

        assertEquals(2, pool.getIdleCount());

        pool.getConnection();
        pool.getConnection();

        assertEquals(2, pool.getActiveCount());

        Thread.sleep(600);

        assertEquals(0, pool.getActiveCount());
        assertEquals(2, pool.getTotalCount());
        assertEquals(2, pool.getIdleCount());
    }

    @Test
    public void testStatisticsTrackBasicUsage() throws SQLException
    {
        ConnectionPool.Stats stats;
        Connection first;
        Connection second;

        pool = ConnectionPool.builder(database).maximum(1).build();

        stats = pool.getStats();

        assertEquals(0, stats.getRequestedCount());
        assertEquals(0, stats.getFailedRequestCount());
        assertEquals(0, stats.getCreatedCount());
        assertEquals(0, stats.getIdleCount());
        assertEquals(0, stats.getActiveCount());
        assertEquals(0, stats.getTotalCount());

        first = pool.getConnection();

        stats = pool.getStats();

        assertEquals(1, stats.getRequestedCount());
        assertEquals(1, stats.getCreatedCount());
        assertEquals(1, stats.getActiveCount());
        assertEquals(0, stats.getIdleCount());

        assertThrows(SQLException.class, () -> pool.getConnection());

        stats = pool.getStats();

        assertEquals(1, stats.getRequestedCount());
        assertEquals(1, stats.getFailedRequestCount());

        first.close();

        stats = pool.getStats();

        assertEquals(1, stats.getReturnedCount());
        assertEquals(1, stats.getIdleCount());

        second = pool.getConnection();

        stats = pool.getStats();

        assertEquals(2, stats.getRequestedCount());
        assertEquals(1, stats.getCreatedCount());
        assertEquals(stats.getIdleCount() + stats.getActiveCount(), stats.getTotalCount());
    }

    @Test
    public void testStatisticsTrackDroppedConnections() throws SQLException
    {
        ConnectionPool.Stats stats;
        Connection borrowed;
        Connection next;
        TestConnection raw;

        pool = ConnectionPool.builder(database).build();

        borrowed = pool.getConnection();

        raw = borrowed.unwrap(TestConnection.class);

        borrowed.close();

        // simulate the connection being killed while it sits idle in the pool
        raw.close();

        next = pool.getConnection();

        stats = pool.getStats();

        assertEquals(1, stats.getDroppedCount());
        assertEquals(2, stats.getRequestedCount());
        assertEquals(2, stats.getCreatedCount());
        assertEquals(0, stats.getDiscardedCount());
        assertEquals(1, stats.getTotalCount());
        assertNotSame(raw, next.unwrap(TestConnection.class));
    }

    @Test
    public void testStatisticsTrackExpiration() throws Exception
    {
        ConnectionPool.Stats stats;
        Connection borrowed;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .build();

        borrowed = pool.getConnection();

        borrowed.close();

        Thread.sleep(400);

        stats = pool.getStats();

        assertEquals(1, stats.getExpiredCount());
        assertEquals(0, stats.getIdleCount());
    }

    @Test
    public void testStatisticsTrackLeaksAndReclaim() throws Exception
    {
        ConnectionPool.Stats stats;
        Connection leaked;
        Connection replacement;

        pool = ConnectionPool.builder(database)
                .maximum(1)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .reclaimOnLeak(true)
                .build();

        leaked = pool.getConnection();

        long deadline = System.currentTimeMillis() + 2000;

        while(pool.getStats().getLeaksReclaimedCount() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(25);

        stats = pool.getStats();

        assertEquals(1, stats.getLeaksDetectedCount());
        assertEquals(1, stats.getLeaksReclaimedCount());
        assertEquals(0, stats.getTotalCount());

        replacement = pool.getConnection();

        stats = pool.getStats();

        assertEquals(2, stats.getRequestedCount());
        assertEquals(2, stats.getCreatedCount());
        assertEquals(1, stats.getTotalCount());
    }

    @Test
    public void testStatisticsTrackReplenishment() throws Exception
    {
        ConnectionPool.Stats stats;
        Connection first;
        Connection second;

        pool = ConnectionPool.builder(database)
                .minimum(2)
                .maximum(5)
                .build();

        stats = pool.getStats();

        assertEquals(2, stats.getCreatedCount());
        assertEquals(0, stats.getReplenishedCount());
        assertEquals(2, stats.getTotalCount());

        first = pool.getConnection();
        second = pool.getConnection();

        first.unwrap(TestConnection.class).close();
        second.unwrap(TestConnection.class).close();

        first.close();
        second.close();

        stats = pool.getStats();

        assertEquals(2, stats.getDiscardedCount());
        assertEquals(0, stats.getTotalCount());

        Thread.sleep(1300);

        stats = pool.getStats();

        assertEquals(2, stats.getReplenishedCount());
        assertEquals(4, stats.getCreatedCount());
        assertEquals(2, stats.getTotalCount());
        assertEquals(2, stats.getIdleCount());
    }

    @Test
    public void testStatisticsTrackShutdown() throws SQLException
    {
        ConnectionPool.Stats stats;
        Connection borrowed;

        pool = ConnectionPool.builder(database).build();

        borrowed = pool.getConnection();

        borrowed.close();

        pool.close();

        stats = pool.getStats();

        assertEquals(1, stats.getClosedOnShutdownCount());
        assertEquals(0, stats.getIdleCount());
        assertEquals(0, stats.getTotalCount());

        assertThrows(SQLException.class, () -> pool.getConnection());

        stats = pool.getStats();

        assertEquals(1, stats.getFailedRequestCount());
    }

    @Test
    public void testLeakIsNotReportedWhileInUse() throws Exception
    {
        AtomicInteger reports = new AtomicInteger();
        Connection borrowed;
        long end;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(150))
                .leakListener((tracked, trace) -> reports.incrementAndGet())
                .build();

        borrowed = pool.getConnection();

        end = System.currentTimeMillis() + 600;

        while(System.currentTimeMillis() < end)
        {
            borrowed.getAutoCommit();

            Thread.sleep(50);
        }

        assertEquals(0, reports.get());
    }

    @Test
    public void testLeakIsReportedOncePerCheckout() throws Exception
    {
        AtomicInteger reports = new AtomicInteger();

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .leakListener((tracked, trace) -> reports.incrementAndGet())
                .build();

        pool.getConnection();

        Thread.sleep(500);

        assertEquals(1, reports.get());
    }

    @Test
    public void testReturnedConnectionIsNotLeaked() throws Exception
    {
        AtomicInteger reports = new AtomicInteger();
        Connection borrowed;

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(true)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .leakListener((tracked, trace) -> reports.incrementAndGet())
                .build();

        borrowed = pool.getConnection();

        borrowed.getAutoCommit();
        borrowed.close();

        Thread.sleep(500);

        assertEquals(0, reports.get());
    }

    @Test
    public void testNoLeakReportsWhenDetectionDisabled() throws Exception
    {
        AtomicInteger reports = new AtomicInteger();

        pool = ConnectionPool.builder(database)
                .connectionTimeout(Duration.ofMillis(100))
                .leakDetection(false)
                .leakDetectionTimeout(Duration.ofMillis(100))
                .leakListener((tracked, trace) -> reports.incrementAndGet())
                .build();

        pool.getConnection();

        Thread.sleep(500);

        assertEquals(0, reports.get());
    }

    @Test
    public void testConnectionWithCredentialsBypassesPool() throws SQLException
    {
        Connection pooled;
        Connection direct;

        pool = ConnectionPool.builder(database).maximum(1).build();

        pooled = pool.getConnection();
        direct = pool.getConnection("user", "password");

        assertNotSame(pooled.unwrap(TestConnection.class), direct.unwrap(TestConnection.class));
        assertEquals(1, pool.getActiveCount());
        assertEquals(1, pool.getTotalCount());

        direct.close();
        pooled.close();
    }

    @Test
    public void testCloseClosesIdleConnections() throws SQLException
    {
        Connection connection;
        TestConnection raw;

        pool = ConnectionPool.builder(database).build();

        connection = pool.getConnection();
        raw = connection.unwrap(TestConnection.class);

        connection.close();

        pool.close();

        assertTrue(raw.isClosed());
        assertEquals(0, pool.getIdleCount());
        assertEquals(0, pool.getTotalCount());
    }

    @Test
    public void testBorrowAfterCloseThrows() throws SQLException
    {
        pool = ConnectionPool.builder(database).build();

        pool.close();

        assertThrows(SQLException.class, () -> pool.getConnection());
    }

    @Test
    public void testInvalidConfiguration()
    {
        assertThrows(ConvirganceException.class, () -> ConnectionPool.builder(database).maximum(0).build());
        assertThrows(ConvirganceException.class, () -> ConnectionPool.builder(database).minimum(-1).build());
        assertThrows(ConvirganceException.class, () -> ConnectionPool.builder(database).minimum(3).maximum(2).build());
        assertThrows(ConvirganceException.class, () -> ConnectionPool.builder(database).connectionTimeout(Duration.ZERO).build());
        assertThrows(ConvirganceException.class, () -> ConnectionPool.builder(database).leakDetectionTimeout(Duration.ZERO).build());
    }

    @Test
    public void testNullSourceRejected()
    {
        assertThrows(IllegalArgumentException.class, () -> ConnectionPool.builder(null));
    }
}