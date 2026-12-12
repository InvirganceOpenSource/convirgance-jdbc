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
package com.invirgance.convirgance.jdbc.tracking;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

/**
 * Tracks a {@link Connection} to support connection leak detection.
 *
 * <p>Most leak detection relies on a simple timer that starts when a connection is
 * retrieved from a pool. Such a timer cannot tell an abandoned connection from one
 * that is legitimately in use. A {@code TrackedConnection} instead wraps the
 * connection — along with every object the connection returns, and every object
 * those objects return, recursively — so that every method call on any of them
 * updates a shared "last activity" timestamp. The connection is idle only when no
 * method has been called on it or on anything derived from it.
 *
 * <p>Together with tracking whether {@link Connection#close()} has been called, this
 * gives a pool a much more accurate signal than elapsed time alone: a connection
 * that has not been closed and has not been used for a while is a strong candidate
 * for a leak, while a connection that is actively being used will never appear idle.
 *
 * <p>This class does not provide pooling itself. It provides the mechanism a pool
 * can use:
 *
 * <pre>{@code
 * TrackedConnection tracked = TrackedConnection.of(dataSource.getConnection());
 * Connection connection = tracked.getConnection();
 *
 * // ... hand the connection out, keeping the tracker for leak scans ...
 *
 * if(tracked.isLeaked(Duration.ofMinutes(5)))
 * {
 *     logger.warn("Possible connection leak: idle " + tracked.getIdleTime()
 *             + ", last call " + tracked.getLastMethod());
 * }
 * }</pre>
 *
 * @author jbanes
 */
public class TrackedConnection
{
    private final Connection connection;
    private final Connection proxy;
    private volatile long lastActivityNanos;
    private volatile long lastActivityMillis;
    private volatile String lastMethod;
    private volatile boolean closed;

    private TrackedConnection(Connection connection)
    {
        this.connection = connection;
        this.lastActivityNanos = System.nanoTime();
        this.lastActivityMillis = System.currentTimeMillis();
        this.proxy = (Connection)TrackingHandler.wrap(this, connection);
    }

    /**
     * Creates a tracker for the provided connection.
     * The connection itself is left untouched; use {@link #getConnection()} for the
     * wrapped connection that should be used in its place.
     *
     * @param connection The connection to track.
     * @return A tracker for the connection.
     */
    public static TrackedConnection of(Connection connection)
    {
        if(connection == null) throw new IllegalArgumentException("connection cannot be null");

        return new TrackedConnection(connection);
    }

    /**
     * Returns the wrapped connection.
     * Every method call on this connection — and on any object it returns, directly
     * or indirectly — is recorded by the tracker.
     *
     * @return The wrapped connection.
     */
    public Connection getConnection()
    {
        return proxy;
    }

    /**
     * Returns whether the connection has been closed.
     * The connection is considered closed if {@link Connection#close()} was called on
     * the wrapped connection, or if the underlying connection reports itself as closed.
     *
     * @return true if the connection has been closed, false otherwise.
     */
    public boolean isClosed()
    {
        if(closed) return true;

        try
        {
            return connection.isClosed();
        }
        catch(SQLException e)
        {
            return false;
        }
    }

    /**
     * Returns how long it has been since any method was called on the connection or on
     * any object derived from it.
     * Idle time begins at zero when the tracker is created and resets to zero on every
     * method call on the wrapped connection or any wrapped object.
     *
     * @return The idle time.
     */
    public Duration getIdleTime()
    {
        return Duration.ofNanos(System.nanoTime() - lastActivityNanos);
    }

    /**
     * Determines whether the connection appears to have been leaked: it has not been
     * closed and has been idle for longer than the provided threshold.
     *
     * @param threshold The idle time beyond which a connection is considered leaked.
     * @return true if the connection appears to have been leaked, false otherwise.
     */
    public boolean isLeaked(Duration threshold)
    {
        if(isClosed()) return false;

        return getIdleTime().compareTo(threshold) > 0;
    }

    /**
     * Returns the wall clock time of the last method call on the connection or on any
     * object derived from it.
     *
     * @return The time of the last activity, in milliseconds since the epoch.
     */
    public long getLastActivity()
    {
        return lastActivityMillis;
    }

    /**
     * Returns a description of the last method called on the connection or on any object
     * derived from it, in the form {@code Interface.method()}.
     *
     * @return The last method called, or null if no method has been called yet.
     */
    public String getLastMethod()
    {
        return lastMethod;
    }

    void recordActivity(Method method)
    {
        lastMethod = method.getDeclaringClass().getSimpleName() + "." + method.getName() + "()";
        lastActivityMillis = System.currentTimeMillis();
        lastActivityNanos = System.nanoTime();
    }

    void markClosed()
    {
        closed = true;
    }
}
