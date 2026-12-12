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

import com.invirgance.convirgance.jdbc.tracking.TrackedConnection;

/**
 * Receives notifications when a {@link ConnectionPool} with leak detection enabled
 * finds a connection that appears to have been leaked.
 *
 * <p>A connection is considered leaked when it has been handed out by the pool, has
 * not been closed, and has not been used — directly or through anything derived from
 * it — for longer than the pool's leak detection timeout. Each leaked connection is
 * reported once per checkout; reporting again requires the connection to be checked
 * out again.</p>
 *
 * <p>By default the pool reports leaks rather than closing them, since a connection
 * that has been idle for a while may still be in legitimate use. It is up to the
 * listener to decide what to do, if anything. When no listener is configured the pool
 * logs a warning instead. Reports include the stack trace of the code that checked the
 * connection out, so a leak can be traced back to where it happened.</p>
 *
 * <p>For systems where correction is preferred over reporting, the pool can be
 * configured to reclaim leaked connections automatically (see
 * {@link ConnectionPool#setReclaimOnLeak(boolean)}). Leaks are still reported to the
 * listener before the connection is closed.</p>
 *
 * <p>Listeners are invoked on the pool's maintenance thread, so they should not
 * block for long.</p>
 *
 * @author jbanes
 * @see ConnectionPool#isLeakDetection()
 * @see TrackedConnection
 */
public interface LeakListener
{
    /**
     * Invoked when the pool detects a connection that appears to have been leaked.
     *
     * @param connection The tracked connection that appears to have been leaked. Use
     *                   {@link TrackedConnection#getIdleTime()} and
     *                   {@link TrackedConnection#getLastMethod()} to inspect how long
     *                   it has been idle and what was last done with it.
     * @param checkoutTrace The stack trace captured when the connection was checked
     *                      out of the pool, with the pool's own frames trimmed away.
     *                      The first element is the application code that requested
     *                      the connection — the call site the leak traces back to.
     */
    public void leaked(TrackedConnection connection, StackTraceElement[] checkoutTrace);
}