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
 * Provides a lightweight connection pool for JDBC.
 *
 * <p>A {@link com.invirgance.convirgance.jdbc.pool.ConnectionPool} wraps any
 * {@link javax.sql.DataSource} and reuses the connections it hands out: closing a
 * pooled connection returns it to the pool instead of closing the physical
 * connection. The pool holds between a configurable minimum and maximum number of
 * connections, and closes idle connections once they have been unused for longer
 * than the connection timeout, down to the minimum.</p>
 *
 * <p>The pool can also detect connection leaks. When leak detection is enabled,
 * connections handed out by the pool are wrapped with the tracking classes from
 * {@link com.invirgance.convirgance.jdbc.tracking}, so the pool can tell an
 * actively used connection from one that has truly been abandoned. Leak detection
 * is off by default.</p>
 *
 * @author jbanes
 * @since 0.4
 */
package com.invirgance.convirgance.jdbc.pool;