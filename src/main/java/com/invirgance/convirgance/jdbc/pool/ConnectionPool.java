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
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * A lightweight connection pool that reuses JDBC connections.
 *
 * <p>The pool wraps any {@link DataSource} and holds between {@code minimum} and
 * {@code maximum} connections to it. Connections handed out by
 * {@link #getConnection()} are pooled: calling {@link Connection#close()} on one
 * returns it to the pool instead of closing the physical connection, so subsequent
 * callers reuse it. When the pool is exhausted a {@link SQLException} is thrown.</p>
 *
 * <p>Idle connections do not live forever. A background maintenance task closes
 * connections that have been unused for longer than the connection timeout, but
 * only down to the minimum number of connections, so a pool configured with a
 * minimum always keeps its baseline connections ready. The connection timeout
 * defaults to 30 seconds and the minimum defaults to zero.</p>
 *
 * <p>Every setting can be read and changed at runtime through its getter and
 * setter, so a pool does not need to be recreated when its configuration changes.
 * Changes settle through the pool's normal lifecycle: the maintenance task applies
 * new limits on its next cycle, and connections are never closed abruptly just
 * because the configuration changed.</p>
 *
 * <p>The pool also keeps statistics on its own usage — how many connections were
 * requested, returned, discarded, dropped, expired, created, and leaked — alongside the
 * current state of the pool, available as a consistent snapshot via
 * {@link #getStats()}.</p>
 *
 * <p>The pool can also watch for connection leaks. When leak detection is enabled,
 * every connection handed out is wrapped with {@link TrackedConnection} from the
 * tracking package, so the pool can tell a connection that is legitimately in use
 * from one that has been checked out and then abandoned: a connection that has not
 * been closed and has not been used for longer than the leak detection timeout is
 * reported to the {@link LeakListener} (or logged when no listener is configured).
 * The pool also records the code that requested each connection — a stack trace
 * captured at checkout — so a leak can be traced back to the place in the
 * application that borrowed it. Capturing a stack trace on every checkout is not
 * free, which is one more reason leak detection is off by default. Leak detection
 * is off by default, and its timeout defaults to 5000 milliseconds. Leaked
 * connections are reported by default, since idleness alone does not prove a
 * leak; for systems where a long-idle checked-out connection is certain to be a
 * bug, the pool can optionally reclaim them automatically: the connection is
 * closed and its slot freed, even while the code holding it still has a
 * reference.</p>
 *
 * <p>The pool is a {@link DataSource} itself, so it can be used anywhere a data
 * source is expected:</p>
 *
 * <pre>{@code
 * ConnectionPool pool = ConnectionPool.builder(source)
 *         .maximum(20)
 *         .minimum(2)
 *         .connectionTimeout(Duration.ofSeconds(30))
 *         .leakDetection(true)
 *         .leakDetectionTimeout(Duration.ofSeconds(5))
 *         .build();
 *
 * DBMS dbms = new DBMS(pool);
 * }</pre>
 *
 * <p>Connections obtained through {@link #getConnection(String, String)} come
 * directly from the underlying data source and are not pooled.</p>
 *
 * @author jbanes
 */
public class ConnectionPool implements DataSource, AutoCloseable
{
    /**
     * The default maximum number of connections: 10.
     */
    public static final int DEFAULT_MAXIMUM = 10;

    /**
     * The default minimum number of connections: 0.
     */
    public static final int DEFAULT_MINIMUM = 0;

    /**
     * The default connection timeout: 30 seconds.
     */
    public static final Duration DEFAULT_CONNECTION_TIMEOUT = Duration.ofSeconds(30);

    /**
     * The default leak detection setting: off.
     */
    public static final boolean DEFAULT_LEAK_DETECTION = false;

    /**
     * The default leak detection timeout: 5000 milliseconds.
     */
    public static final Duration DEFAULT_LEAK_DETECTION_TIMEOUT = Duration.ofMillis(5000);

    /**
     * The default for automatically reclaiming leaked connections: off.
     */
    public static final boolean DEFAULT_RECLAIM_ON_LEAK = false;

    private static final Logger logger = Logger.getLogger(ConnectionPool.class.getName());

    private final DataSource source;
    private int maximum;
    private int minimum;
    private Duration connectionTimeout;
    private boolean leakDetection;
    private Duration leakDetectionTimeout;
    private LeakListener leakListener;
    private boolean reclaimOnLeak;
    private final Object lock = new Object();
    private final Deque<Entry> idle = new ArrayDeque<>();
    private final List<Entry> active = new ArrayList<>();
    private final ScheduledExecutorService sweeper;
    private int total;
    private boolean shutdown;
    private long requested;
    private long failedRequests;
    private long returned;
    private long discarded;
    private long dropped;
    private long created;
    private long replenished;
    private long expired;
    private long leaksDetected;
    private long leaksReclaimed;
    private long replenishFailures;
    private long closedOnShutdown;

    /**
     * Create a new ConnectionPool with default settings. Alternative to using
     * <code>ConnectionPool.builder(source).build()</code>.
     * 
     * @param source The data source the pool will draw connections from.
     * @throws SQLException If the pool could not open its minimum connections.
     */
    public ConnectionPool(DataSource source) throws SQLException
    {
        this(builder(source));
    }
    
    private ConnectionPool(Builder builder) throws SQLException
    {
        Connection connection;
        Entry entry;

        this.source = builder.source;
        this.maximum = builder.maximum;
        this.minimum = builder.minimum;
        this.connectionTimeout = builder.connectionTimeout;
        this.leakDetection = builder.leakDetection;
        this.leakDetectionTimeout = builder.leakDetectionTimeout;
        this.leakListener = builder.leakListener;
        this.reclaimOnLeak = builder.reclaimOnLeak;

        try
        {
            for(int i = 0; i < minimum; i++)
            {
                connection = source.getConnection();
                entry = new Entry(connection);

                entry.lastUsed = System.currentTimeMillis();

                created++;

                idle.addLast(entry);
                total++;
            }
        }
        catch(SQLException e)
        {
            for(Entry opened : idle) closeQuietly(opened.connection);

            idle.clear();
            total = 0;

            throw e;
        }

        this.sweeper = createSweeper();
    }

    /**
     * Returns a builder for creating a new connection pool.
     *
     * @param source The data source the pool will draw connections from.
     * @return The builder.
     */
    public static Builder builder(DataSource source)
    {
        return new Builder(source);
    }

    /**
     * Returns a pooled connection to the database.
     *
     * <p>If an idle connection is available it is reused. Otherwise a new connection
     * is opened, unless the pool already holds {@link #getMaximum()} connections, in
     * which case the pool is exhausted and an exception is thrown.</p>
     *
     * <p>The returned connection should be closed when it is no longer needed.
     * Closing a pooled connection returns it to the pool for reuse.</p>
     *
     * @return A connection to the database.
     * @throws SQLException If the pool is closed or exhausted, or a connection could
     *                      not be opened.
     */
    @Override
    public Connection getConnection() throws SQLException
    {
        Entry entry;

        synchronized(lock)
        {
            if(shutdown)
            {
                failedRequests++;
                throw new SQLException("The connection pool is closed");
            }

            entry = borrow();
        }

        return PooledConnection.wrap(this, entry);
    }

    /**
     * Returns a connection using the provided credentials.
     *
     * <p>Such connections come directly from the underlying data source and are not
     * pooled, since pooled connections belong to the pool's own configuration.</p>
     *
     * @param username The username.
     * @param password The password.
     * @return A connection to the database.
     * @throws SQLException If the username and password are incorrect or the
     *                      connection otherwise fails.
     */
    @Override
    public Connection getConnection(String username, String password) throws SQLException
    {
        return source.getConnection(username, password);
    }

    /**
     * Returns the maximum number of connections the pool will hold.
     *
     * @return The maximum.
     */
    public int getMaximum()
    {
        synchronized(lock)
        {
            return maximum;
        }
    }

    /**
     * Sets the maximum number of connections the pool will hold.
     *
     * <p>Lowering the maximum below the number of connections the pool currently
     * holds does not close any of them; the pool simply stops opening new ones and
     * lets the existing connections be released as they are closed or expire.</p>
     *
     * @param maximum The maximum.
     * @throws ConvirganceException If the maximum is less than 1 or less than the
     *                              current minimum.
     */
    public void setMaximum(int maximum)
    {
        synchronized(lock)
        {
            if(maximum < 1) throw new ConvirganceException("The maximum number of connections must be at least 1");
            if(maximum < this.minimum) throw new ConvirganceException("The maximum number of connections (" + maximum + ") cannot be less than the minimum (" + this.minimum + ")");

            this.maximum = maximum;
        }
    }

    /**
     * Returns the minimum number of connections the pool will retain.
     *
     * @return The minimum.
     */
    public int getMinimum()
    {
        synchronized(lock)
        {
            return minimum;
        }
    }

    /**
     * Sets the minimum number of connections the pool will retain.
     *
     * <p>Raising the minimum causes the pool to replenish itself back up to the new
     * value on its next maintenance cycle. Lowering it allows idle connections above
     * the new minimum to close once the connection timeout elapses.</p>
     *
     * @param minimum The minimum.
     * @throws ConvirganceException If the minimum is negative or greater than the
     *                              current maximum.
     */
    public void setMinimum(int minimum)
    {
        synchronized(lock)
        {
            if(minimum < 0) throw new ConvirganceException("The minimum number of connections cannot be negative");
            if(minimum > this.maximum) throw new ConvirganceException("The minimum number of connections (" + minimum + ") cannot be greater than the maximum (" + this.maximum + ")");

            this.minimum = minimum;
        }
    }

    /**
     * Returns how long an idle connection is kept before it is closed.
     *
     * <p>Connections that have been unused for at least this long are closed down to
     * the {@link #getMinimum()} number of connections.</p>
     *
     * @return The connection timeout.
     */
    public Duration getConnectionTimeout()
    {
        synchronized(lock)
        {
            return connectionTimeout;
        }
    }

    /**
     * Sets how long an idle connection is kept before it is closed, down to the
     * minimum number of connections.
     *
     * <p>The change takes effect on the pool's next maintenance cycle.</p>
     *
     * @param connectionTimeout The connection timeout.
     * @throws IllegalArgumentException If the timeout is null.
     * @throws ConvirganceException If the timeout is not greater than zero.
     */
    public void setConnectionTimeout(Duration connectionTimeout)
    {
        if(connectionTimeout == null) throw new IllegalArgumentException("connectionTimeout cannot be null");
        if(connectionTimeout.toMillis() < 1) throw new ConvirganceException("The connection timeout must be greater than zero");

        synchronized(lock)
        {
            this.connectionTimeout = connectionTimeout;
        }
    }

    /**
     * Returns whether leak detection is enabled.
     *
     * @return true if leak detection is enabled, false otherwise.
     */
    public boolean isLeakDetection()
    {
        synchronized(lock)
        {
            return leakDetection;
        }
    }

    /**
     * Enables or disables connection leak detection.
     *
     * <p>Enabling leak detection applies to connections checked out after the
     * change; connections that were already checked out are not tracked and are
     * never reported. Disabling it stops leak reports for connections that are
     * still checked out.</p>
     *
     * @param leakDetection true to enable leak detection, false to disable it.
     */
    public void setLeakDetection(boolean leakDetection)
    {
        synchronized(lock)
        {
            this.leakDetection = leakDetection;
        }
    }

    /**
     * Returns how long a checked out connection may remain unused before it is
     * reported as leaked.
     *
     * @return The leak detection timeout.
     */
    public Duration getLeakDetectionTimeout()
    {
        synchronized(lock)
        {
            return leakDetectionTimeout;
        }
    }

    /**
     * Sets how long a checked out connection may remain unused before it is
     * reported as leaked.
     *
     * <p>The change takes effect on the pool's next maintenance cycle.</p>
     *
     * @param leakDetectionTimeout The leak detection timeout.
     * @throws IllegalArgumentException If the timeout is null.
     * @throws ConvirganceException If the timeout is not greater than zero.
     */
    public void setLeakDetectionTimeout(Duration leakDetectionTimeout)
    {
        if(leakDetectionTimeout == null) throw new IllegalArgumentException("leakDetectionTimeout cannot be null");
        if(leakDetectionTimeout.toMillis() < 1) throw new ConvirganceException("The leak detection timeout must be greater than zero");

        synchronized(lock)
        {
            this.leakDetectionTimeout = leakDetectionTimeout;
        }
    }

    /**
     * Returns the listener notified when a leak is detected.
     *
     * @return The listener, or null if leaks are logged instead.
     */
    public LeakListener getLeakListener()
    {
        synchronized(lock)
        {
            return leakListener;
        }
    }

    /**
     * Sets the listener notified when a leak is detected. Setting null restores the
     * default behavior of logging leaks instead.
     *
     * @param leakListener The listener.
     */
    public void setLeakListener(LeakListener leakListener)
    {
        synchronized(lock)
        {
            this.leakListener = leakListener;
        }
    }

    /**
     * Returns whether connections detected as leaked are reclaimed automatically.
     *
     * @return true if leaked connections are closed and their slots freed, false if
     *         they are only reported.
     */
    public boolean isReclaimOnLeak()
    {
        synchronized(lock)
        {
            return reclaimOnLeak;
        }
    }

    /**
     * Sets whether connections detected as leaked are reclaimed automatically.
     *
     * <p>When enabled, a connection detected as leaked is closed and its slot
     * freed, even though the code holding it still has a reference: further use of
     * that connection will fail, and closing it later has no effect. If a minimum
     * number of connections is configured, the pool replenishes itself on the next
     * maintenance cycle.</p>
     *
     * <p>Reclamation only has an effect while leak detection is enabled, since
     * leaks are only identified by detection.</p>
     *
     * @param reclaimOnLeak true to reclaim leaked connections, false to only report them.
     */
    public void setReclaimOnLeak(boolean reclaimOnLeak)
    {
        synchronized(lock)
        {
            this.reclaimOnLeak = reclaimOnLeak;
        }
    }

    /**
     * Returns the number of connections currently sitting idle in the pool.
     *
     * @return The idle count.
     */
    public int getIdleCount()
    {
        synchronized(lock)
        {
            return idle.size();
        }
    }

    /**
     * Returns the number of connections currently checked out of the pool.
     *
     * @return The active count.
     */
    public int getActiveCount()
    {
        synchronized(lock)
        {
            return active.size();
        }
    }

    /**
     * Returns the total number of connections the pool holds, idle and checked out
     * together.
     *
     * @return The total count.
     */
    public int getTotalCount()
    {
        synchronized(lock)
        {
            return total;
        }
    }

    /**
     * Returns a snapshot of the pool's usage statistics.
     *
     * <p>The snapshot combines cumulative counters — how many connections were
     * requested, returned, discarded, dropped, expired, created, and leaked — with the
     * current gauges of the pool's state. All values are captured together at a
     * single point in time, so the gauges are internally consistent and line up
     * with the counters.</p>
     *
     * @return The statistics snapshot.
     */
    public Stats getStats()
    {
        return new Stats(this);
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException
    {
        return source.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException
    {
        source.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException
    {
        source.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException
    {
        return source.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException
    {
        return source.getParentLogger();
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException
    {
        if(iface.isInstance(this)) return (T)this;

        return source.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException
    {
        return iface.isInstance(this) || source.isWrapperFor(iface);
    }

    /**
     * Shuts the pool down, closing every idle connection.
     *
     * <p>Connections that are still checked out are unaffected; they are closed when
     * they are returned to the pool. Any attempt to borrow a connection afterwards
     * fails.</p>
     */
    @Override
    public void close()
    {
        List<Entry> entries;

        synchronized(lock)
        {
            if(shutdown) return;

            shutdown = true;

            entries = new ArrayList<>(idle);

            closedOnShutdown += entries.size();

            idle.clear();
            total -= entries.size();
        }

        sweeper.shutdownNow();

        for(Entry entry : entries) closeQuietly(entry.connection);
    }

    private Entry borrow() throws SQLException
    {
        Entry entry;

        while(true)
        {
            entry = idle.poll();

            if(entry != null)
            {
                if(isUsable(entry))
                {
                    requested++;
                    return checkout(entry);
                }

                total--;
                dropped++;
            }

            if(total >= maximum)
            {
                failedRequests++;
                throw new SQLException("Connection pool is exhausted: " + maximum + " connections in use");
            }

            try
            {
                entry = new Entry(source.getConnection());
            }
            catch(SQLException e)
            {
                failedRequests++;
                throw e;
            }

            created++;
            requested++;
            total++;

            return checkout(entry);
        }
    }

    private Entry checkout(Entry entry)
    {
        if(leakDetection)
        {
            entry.tracked = TrackedConnection.of(entry.connection);
            entry.checkout = captureCheckout();
        }

        entry.leakReported = false;
        active.add(entry);

        return entry;
    }

    /**
     * Captures the stack trace of the code that requested a connection, trimming
     * away the pool's own frames so that the first element is the application's
     * call site.
     */
    private static StackTraceElement[] captureCheckout()
    {
        StackTraceElement[] trace = new Throwable().getStackTrace();
        String poolClass = ConnectionPool.class.getName();
        int start = 0;

        while(start < trace.length && trace[start].getClassName().equals(poolClass)) start++;

        return Arrays.copyOfRange(trace, start, trace.length);
    }

    private boolean isUsable(Entry entry)
    {
        try
        {
            return !entry.connection.isClosed();
        }
        catch(SQLException e)
        {
            return false;
        }
    }

    void returnConnection(PooledConnection handler)
    {
        Entry entry = handler.entry;
        boolean discard;

        synchronized(lock)
        {
            if(handler.returned) return;

            handler.returned = true;

            if(entry.reclaimed) return;

            active.remove(entry);
            entry.tracked = null;
            entry.checkout = null;
            discard = shutdown;
        }

        if(!discard && !isClean(entry)) discard = true;

        synchronized(lock)
        {
            if(shutdown) discard = true;

            if(discard)
            {
                total--;
                discarded++;
            }
            else
            {
                returned++;
                entry.lastUsed = System.currentTimeMillis();
                idle.addLast(entry);
            }
        }

        if(discard) closeQuietly(entry.connection);
    }

    /**
     * Restores a connection to a clean state before it goes back into the pool.
     * A connection left in a transaction is rolled back and returned to auto-commit
     * mode; a connection that cannot be cleaned is reported as unusable so it can
     * be discarded.
     */
    private boolean isClean(Entry entry)
    {
        try
        {
            if(entry.connection.isClosed()) return false;

            if(!entry.connection.getAutoCommit())
            {
                entry.connection.rollback();
                entry.connection.setAutoCommit(true);
            }

            return true;
        }
        catch(SQLException e)
        {
            return false;
        }
    }

    private ScheduledExecutorService createSweeper()
    {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "convirgance-connection-pool");

            thread.setDaemon(true);

            return thread;
        };

        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(factory);

        scheduleSweep(executor);

        return executor;
    }

    /**
     * Schedules the next maintenance sweep. Each sweep reschedules itself when it
     * finishes, using the sweep period in effect at that moment, so changes to the
     * settings that influence the period take effect on the following cycle.
     */
    private void scheduleSweep(ScheduledExecutorService executor)
    {
        long period = sweepPeriod();

        executor.schedule(() -> {
            try
            {
                sweep();
            }
            catch(RuntimeException e)
            {
                logger.log(Level.WARNING, "Connection pool maintenance failed", e);
            }
            finally
            {
                synchronized(lock)
                {
                    if(!shutdown) scheduleSweep(executor);
                }
            }
        }, period, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns how often the maintenance task runs. The period is half the shortest
     * relevant timeout, clamped between 10 milliseconds and one second, so short
     * timeouts are honored promptly without busy-waiting on long ones.
     */
    private long sweepPeriod()
    {
        long timeout = connectionTimeout.toMillis();

        if(leakDetection) timeout = Math.min(timeout, leakDetectionTimeout.toMillis());

        return Math.max(10L, Math.min(1000L, timeout / 2));
    }

    private void sweep()
    {
        List<Entry> expiredEntries = new ArrayList<>();
        List<DetectedLeak> leaked = new ArrayList<>();
        List<Entry> reclaiming = new ArrayList<>();
        long now;
        long timeout;
        Iterator<Entry> iterator;
        Entry expiring;
        int deficit;

        synchronized(lock)
        {
            if(shutdown) return;

            if(leakDetection)
            {
                for(Entry entry : active)
                {
                    if(entry.leakReported || entry.tracked == null) continue;

                    if(entry.tracked.isLeaked(leakDetectionTimeout))
                    {
                        entry.leakReported = true;
                        leaksDetected++;
                        leaked.add(new DetectedLeak(entry, reclaimOnLeak));

                        if(reclaimOnLeak)
                        {
                            entry.reclaimed = true;
                            leaksReclaimed++;
                            reclaiming.add(entry);
                        }
                    }
                }

                for(Entry entry : reclaiming)
                {
                    active.remove(entry);
                    entry.tracked = null;
                    entry.checkout = null;
                    total--;
                }
            }

            now = System.currentTimeMillis();
            timeout = connectionTimeout.toMillis();
            iterator = idle.iterator();

            while(iterator.hasNext())
            {
                if(idle.size() <= minimum) break;

                expiring = iterator.next();

                if(now - expiring.lastUsed < timeout) break;

                iterator.remove();
                expiredEntries.add(expiring);
                expired++;
                total--;
            }

            deficit = minimum - total;
        }

        for(DetectedLeak leak : leaked)
        {
            reportLeak(leak);

            if(leak.reclaim) closeQuietly(leak.connection);
        }

        for(Entry entry : expiredEntries) closeQuietly(entry.connection);

        for(int i = 0; i < deficit; i++) replenish();
    }

    private void replenish()
    {
        Entry entry;
        boolean accepted;

        try
        {
            entry = new Entry(source.getConnection());
        }
        catch(SQLException e)
        {
            synchronized(lock)
            {
                replenishFailures++;
            }

            logger.log(Level.WARNING, "Unable to replenish the connection pool", e);

            return;
        }

        entry.lastUsed = System.currentTimeMillis();

        synchronized(lock)
        {
            created++;
            replenished++;

            accepted = !shutdown && total < maximum;

            if(accepted)
            {
                total++;
                idle.addLast(entry);
            }
        }

        if(!accepted) closeQuietly(entry.connection);
    }

    private void reportLeak(DetectedLeak leak)
    {
        if(leakListener != null) leakListener.leaked(leak.tracked, leak.checkout);
        else logger.warning(buildLeakMessage(leak));
    }

    /**
     * Builds the warning logged when a leak is detected and no listener is
     * configured, including the stack trace of the code that checked the
     * connection out.
     */
    private String buildLeakMessage(DetectedLeak leak)
    {
        StringBuilder message = new StringBuilder();

        message.append("Possible connection leak: idle ").append(leak.tracked.getIdleTime()).append(", last call ").append(leak.tracked.getLastMethod());
        message.append(System.lineSeparator()).append("The connection was checked out at:");

        for(StackTraceElement frame : leak.checkout) message.append(System.lineSeparator()).append("\tat ").append(frame);

        return message.toString();
    }

    private void closeQuietly(Connection connection)
    {
        try
        {
            connection.close();
        }
        catch(SQLException e)
        {
            logger.log(Level.WARNING, "Unable to close a pooled connection", e);
        }
    }

    /**
     * A connection held by the pool, with the tracking information needed to manage
     * its lifecycle.
     */
    static final class Entry
    {
        final Connection connection;
        TrackedConnection tracked;
        StackTraceElement[] checkout;
        long lastUsed;
        boolean leakReported;
        boolean reclaimed;

        Entry(Connection connection)
        {
            this.connection = connection;
        }
    }

    /**
     * A leak found during a sweep, with the details snapshotted at detection time
     * so they remain available even if the connection is returned to the pool
     * before the report is made.
     */
    private static final class DetectedLeak
    {
        final Connection connection;
        final TrackedConnection tracked;
        final StackTraceElement[] checkout;
        final boolean reclaim;

        DetectedLeak(Entry entry, boolean reclaim)
        {
            this.connection = entry.connection;
            this.tracked = entry.tracked;
            this.checkout = entry.checkout;
            this.reclaim = reclaim;
        }
    }

    /**
     * A point-in-time snapshot of a connection pool's usage statistics.
     *
     * <p>Counters are cumulative totals since the pool was created; they never
     * decrease and are not reset. Gauges are the pool's current state at the moment
     * the snapshot was taken. All values are captured together under the pool's
     * lock, so the gauges are internally consistent (idle plus active always equals
     * total) and line up with the counters.</p>
     *
     * @author jbanes
     */
    public static final class Stats
    {
        private final long requested;
        private final long failedRequests;
        private final long returned;
        private final long discarded;
        private final long dropped;
        private final long created;
        private final long replenished;
        private final long expired;
        private final long leaksDetected;
        private final long leaksReclaimed;
        private final long replenishFailures;
        private final long closedOnShutdown;
        private final int idleCount;
        private final int activeCount;
        private final int totalCount;

        Stats(ConnectionPool pool)
        {
            synchronized(pool.lock)
            {
                this.requested = pool.requested;
                this.failedRequests = pool.failedRequests;
                this.returned = pool.returned;
                this.discarded = pool.discarded;
                this.dropped = pool.dropped;
                this.created = pool.created;
                this.replenished = pool.replenished;
                this.expired = pool.expired;
                this.leaksDetected = pool.leaksDetected;
                this.leaksReclaimed = pool.leaksReclaimed;
                this.replenishFailures = pool.replenishFailures;
                this.closedOnShutdown = pool.closedOnShutdown;
                this.idleCount = pool.idle.size();
                this.activeCount = pool.active.size();
                this.totalCount = pool.total;
            }
        }

        /**
         * Returns the number of connections the pool has successfully handed out.
         *
         * @return The requested count.
         */
        public long getRequestedCount()
        {
            return requested;
        }

        /**
         * Returns the number of connection requests that failed, because the pool
         * was exhausted or closed, or a connection could not be opened.
         *
         * @return The failed request count.
         */
        public long getFailedRequestCount()
        {
            return failedRequests;
        }

        /**
         * Returns the number of connections returned to the pool after being
         * closed.
         *
         * @return The returned count.
         */
        public long getReturnedCount()
        {
            return returned;
        }

        /**
         * Returns the number of connections closed on return instead of being
         * re-pooled, because they were broken, could not be cleaned, or the pool
         * was shutting down.
         *
         * @return The discarded count.
         */
        public long getDiscardedCount()
        {
            return discarded;
        }

        /**
         * Returns the number of connections found closed or broken while idle in
         * the pool, discarded when a connection was requested.
         *
         * @return The dropped count.
         */
        public long getDroppedCount()
        {
            return dropped;
        }

        /**
         * Returns the number of physical connections opened from the underlying
         * data source.
         *
         * @return The created count.
         */
        public long getCreatedCount()
        {
            return created;
        }

        /**
         * Returns the number of connections opened by the maintenance task to
         * restore the minimum.
         *
         * @return The replenished count.
         */
        public long getReplenishedCount()
        {
            return replenished;
        }

        /**
         * Returns the number of idle connections closed for being unused longer
         * than the connection timeout.
         *
         * @return The expired count.
         */
        public long getExpiredCount()
        {
            return expired;
        }

        /**
         * Returns the number of leaks detected, counted once per checkout.
         *
         * @return The leaks detected count.
         */
        public long getLeaksDetectedCount()
        {
            return leaksDetected;
        }

        /**
         * Returns the number of leaked connections closed and reclaimed.
         *
         * @return The leaks reclaimed count.
         */
        public long getLeaksReclaimedCount()
        {
            return leaksReclaimed;
        }

        /**
         * Returns the number of failures to open a connection while replenishing
         * the minimum.
         *
         * @return The replenish failure count.
         */
        public long getReplenishFailureCount()
        {
            return replenishFailures;
        }

        /**
         * Returns the number of idle connections closed when the pool was shut
         * down.
         *
         * @return The closed on shutdown count.
         */
        public long getClosedOnShutdownCount()
        {
            return closedOnShutdown;
        }

        /**
         * Returns the number of connections currently sitting idle in the pool.
         *
         * @return The idle count.
         */
        public int getIdleCount()
        {
            return idleCount;
        }

        /**
         * Returns the number of connections currently checked out of the pool.
         *
         * @return The active count.
         */
        public int getActiveCount()
        {
            return activeCount;
        }

        /**
         * Returns the number of connections the pool currently holds, idle and
         * checked out together.
         *
         * @return The total count.
         */
        public int getTotalCount()
        {
            return totalCount;
        }
    }

    /**
     * A builder for creating {@link ConnectionPool}s.
     */
    public static class Builder
    {
        private final DataSource source;
        private int maximum = DEFAULT_MAXIMUM;
        private int minimum = DEFAULT_MINIMUM;
        private Duration connectionTimeout = DEFAULT_CONNECTION_TIMEOUT;
        private boolean leakDetection = DEFAULT_LEAK_DETECTION;
        private Duration leakDetectionTimeout = DEFAULT_LEAK_DETECTION_TIMEOUT;
        private LeakListener leakListener;
        private boolean reclaimOnLeak = DEFAULT_RECLAIM_ON_LEAK;

        Builder(DataSource source)
        {
            if(source == null) throw new IllegalArgumentException("source cannot be null");

            this.source = source;
        }

        /**
         * Builds and validates the connection pool.
         *
         * <p>When a minimum number of connections is configured, the pool opens that
         * many connections immediately so they are ready to use.</p>
         *
         * @return The connection pool.
         * @throws ConvirganceException If the configuration is invalid.
         * @throws SQLException If the pool could not open its minimum connections.
         */
        public ConnectionPool build() throws SQLException
        {
            if(maximum < 1) throw new ConvirganceException("The maximum number of connections must be at least 1");
            if(minimum < 0) throw new ConvirganceException("The minimum number of connections cannot be negative");
            if(minimum > maximum) throw new ConvirganceException("The minimum number of connections (" + minimum + ") cannot be greater than the maximum (" + maximum + ")");
            if(connectionTimeout == null || connectionTimeout.toMillis() < 1) throw new ConvirganceException("The connection timeout must be greater than zero");
            if(leakDetectionTimeout == null || leakDetectionTimeout.toMillis() < 1) throw new ConvirganceException("The leak detection timeout must be greater than zero");

            return new ConnectionPool(this);
        }

        /**
         * Sets the maximum number of connections the pool will hold.
         * Defaults to {@link ConnectionPool#DEFAULT_MAXIMUM}.
         *
         * @param maximum The maximum.
         * @return This builder.
         */
        public Builder maximum(int maximum)
        {
            this.maximum = maximum;

            return this;
        }

        /**
         * Sets the minimum number of connections the pool will retain. Idle
         * connections are never closed below this count, and the pool replenishes
         * itself back up to it. Defaults to {@link ConnectionPool#DEFAULT_MINIMUM}
         * (zero).
         *
         * @param minimum The minimum.
         * @return This builder.
         */
        public Builder minimum(int minimum)
        {
            this.minimum = minimum;

            return this;
        }

        /**
         * Sets how long an idle connection is kept before it is closed, down to the
         * minimum number of connections. Defaults to
         * {@link ConnectionPool#DEFAULT_CONNECTION_TIMEOUT} (30 seconds).
         *
         * @param connectionTimeout The connection timeout.
         * @return This builder.
         */
        public Builder connectionTimeout(Duration connectionTimeout)
        {
            if(connectionTimeout == null) throw new IllegalArgumentException("connectionTimeout cannot be null");

            this.connectionTimeout = connectionTimeout;

            return this;
        }

        /**
         * Enables or disables connection leak detection. Defaults to
         * {@link ConnectionPool#DEFAULT_LEAK_DETECTION} (off).
         *
         * @param leakDetection true to enable leak detection, false to disable it.
         * @return This builder.
         */
        public Builder leakDetection(boolean leakDetection)
        {
            this.leakDetection = leakDetection;

            return this;
        }

        /**
         * Sets how long a checked out connection may remain unused before it is
         * reported as leaked. Defaults to
         * {@link ConnectionPool#DEFAULT_LEAK_DETECTION_TIMEOUT} (5000 milliseconds).
         *
         * @param leakDetectionTimeout The leak detection timeout.
         * @return This builder.
         */
        public Builder leakDetectionTimeout(Duration leakDetectionTimeout)
        {
            if(leakDetectionTimeout == null) throw new IllegalArgumentException("leakDetectionTimeout cannot be null");

            this.leakDetectionTimeout = leakDetectionTimeout;

            return this;
        }

        /**
         * Sets the listener notified when a leak is detected. When no listener is
         * configured, leaks are logged instead.
         *
         * @param leakListener The listener.
         * @return This builder.
         */
        public Builder leakListener(LeakListener leakListener)
        {
            this.leakListener = leakListener;

            return this;
        }

        /**
         * Enables or disables automatic reclamation of connections detected as
         * leaked. Reclaimed connections are closed and their slots freed, even
         * though the code holding them still has a reference. Defaults to
         * {@link ConnectionPool#DEFAULT_RECLAIM_ON_LEAK} (off).
         *
         * @param reclaimOnLeak true to reclaim leaked connections, false to only report them.
         * @return This builder.
         */
        public Builder reclaimOnLeak(boolean reclaimOnLeak)
        {
            this.reclaimOnLeak = reclaimOnLeak;

            return this;
        }
    }
}