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

/**
 * Provides connection leak detection for JDBC.
 *
 * <p>Traditional leak detection starts a timer when a connection is retrieved from
 * a pool and reports the connection as leaked once the timer expires. That approach
 * cannot tell an abandoned connection from one that is legitimately in use. The
 * classes in this package wrap a {@link java.sql.Connection} — along with every
 * object the connection returns, and every object those objects return, recursively
 * — so that every method call on any of them updates a shared "last activity"
 * timestamp. A connection is only idle when no method has been called on it or on
 * anything derived from it, which gives a pool a much more accurate signal for
 * detecting connections that have actually been abandoned.
 *
 * <p>See {@link com.invirgance.convirgance.jdbc.tracking.TrackedConnection} for the
 * entry point.
 *
 * @author jbanes
 * @since 0.4
 */
package com.invirgance.convirgance.jdbc.tracking;
