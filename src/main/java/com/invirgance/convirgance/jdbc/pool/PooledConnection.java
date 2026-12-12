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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The invocation handler behind the pooled {@link Connection} handed out by a
 * {@link ConnectionPool}.
 *
 * <p>Every method call is delegated to the underlying connection — the tracking
 * wrapper when leak detection is enabled, the physical connection otherwise — with
 * one exception: {@link Connection#close()} is intercepted so the connection is
 * returned to the pool instead of being closed.</p>
 *
 * <p>Like the tracking wrappers, this handler creates dynamic proxies that
 * implement every interface the wrapped connection implements, so pooled
 * connections remain castable to the JDBC types callers expect.</p>
 *
 * @author jbanes
 */
class PooledConnection implements InvocationHandler
{
    private final ConnectionPool pool;
    final ConnectionPool.Entry entry;
    private final Connection connection;
    volatile boolean returned;

    private PooledConnection(ConnectionPool pool, ConnectionPool.Entry entry)
    {
        this.pool = pool;
        this.entry = entry;
        this.connection = entry.tracked != null ? entry.tracked.getConnection() : entry.connection;
    }

    /**
     * Creates the pooled connection wrapper for the provided entry.
     *
     * @param pool The pool that owns the entry.
     * @param entry The entry being handed out.
     * @return The connection to hand to the caller.
     */
    static Connection wrap(ConnectionPool pool, ConnectionPool.Entry entry)
    {
        PooledConnection handler = new PooledConnection(pool, entry);
        Class<?>[] interfaces = collectInterfaces(handler.connection);
        ClassLoader loader = handler.connection.getClass().getClassLoader();

        if(loader == null) loader = PooledConnection.class.getClassLoader();

        return (Connection)Proxy.newProxyInstance(loader, interfaces, handler);
    }

    /**
     * Returns every interface implemented by the wrapped connection, across its
     * entire class hierarchy, so the wrapper can be cast to any of them.
     *
     * @param connection The connection being wrapped.
     * @return The interfaces to implement.
     */
    private static Class<?>[] collectInterfaces(Connection connection)
    {
        Set<Class<?>> interfaces = new LinkedHashSet<>();

        for(Class<?> type = connection.getClass(); type != null; type = type.getSuperclass())
        {
            for(Class<?> iface : type.getInterfaces()) interfaces.add(iface);
        }

        return interfaces.toArray(new Class<?>[0]);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable
    {
        if(method.getDeclaringClass() == Object.class) return invokeObjectMethod(method, args);

        if(isClose(method))
        {
            pool.returnConnection(this);

            return null;
        }

        try
        {
            return method.invoke(connection, args);
        }
        catch(InvocationTargetException e)
        {
            throw e.getCause();
        }
    }

    /**
     * Handles equals, hashCode, and toString by delegating to the wrapped
     * connection. When the compared object is another pooled connection wrapper,
     * the comparison falls through to the underlying connections, so two wrappers
     * around the same connection remain equal.
     *
     * @param method The Object method invoked.
     * @param args The invocation arguments.
     * @return The method result.
     */
    private Object invokeObjectMethod(Method method, Object[] args)
    {
        Object other;
        Object handler;

        if(method.getName().equals("equals") && args != null && args.length == 1)
        {
            other = args[0];

            if(other != null && Proxy.isProxyClass(other.getClass()))
            {
                handler = Proxy.getInvocationHandler(other);

                if(handler instanceof PooledConnection) other = ((PooledConnection)handler).connection;
            }

            return connection.equals(other);
        }

        if(method.getName().equals("hashCode")) return connection.hashCode();

        return connection.toString();
    }

    private static boolean isClose(Method method)
    {
        return method.getName().equals("close") && method.getParameterTypes().length == 0;
    }
}