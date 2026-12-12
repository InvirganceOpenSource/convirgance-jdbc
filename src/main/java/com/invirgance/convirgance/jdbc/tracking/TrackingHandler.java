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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Ref;
import java.sql.RowId;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Struct;
import java.sql.Wrapper;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * An {@link InvocationHandler} that records activity on a {@link TrackedConnection}
 * and delegates every call to the object being wrapped.
 *
 * <p>The handler creates dynamic proxies that implement every interface the wrapped
 * object implements, so wrappers remain castable to the JDBC types callers expect.
 * Any JDBC object returned from a wrapped object is wrapped as well, which extends
 * tracking to the full object graph reachable from the connection.
 *
 * <p>Note that not every JDBC type extends {@link Wrapper}: {@link Savepoint},
 * {@link Blob}, {@link Clob}, {@link Array}, {@link Struct}, {@link Ref},
 * {@link SQLXML}, and {@link RowId} do not. Those are checked explicitly so that
 * calls on them are tracked too.
 *
 * @author jbanes
 */
class TrackingHandler implements InvocationHandler
{
    private final TrackedConnection tracker;
    private final Object target;

    TrackingHandler(TrackedConnection tracker, Object target)
    {
        this.tracker = tracker;
        this.target = target;
    }

    /**
     * Wraps a JDBC object so that calls on it are recorded by the tracker.
     *
     * @param tracker The tracker recording activity.
     * @param target The object to wrap.
     * @return The wrapped object.
     */
    static Object wrap(TrackedConnection tracker, Object target)
    {
        Class<?>[] interfaces = collectInterfaces(target);
        ClassLoader loader = target.getClass().getClassLoader();

        if(loader == null) loader = TrackingHandler.class.getClassLoader();

        return Proxy.newProxyInstance(loader, interfaces, new TrackingHandler(tracker, target));
    }

    /**
     * Returns every interface implemented by the target, across its entire class
     * hierarchy, so the wrapper can be cast to any of them.
     *
     * @param target The object being wrapped.
     * @return The interfaces to implement.
     */
    private static Class<?>[] collectInterfaces(Object target)
    {
        Set<Class<?>> interfaces = new LinkedHashSet<>();

        for(Class<?> type = target.getClass(); type != null; type = type.getSuperclass())
        {
            for(Class<?> iface : type.getInterfaces()) interfaces.add(iface);
        }

        return interfaces.toArray(new Class<?>[0]);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable
    {
        Object result;

        if(method.getDeclaringClass() == Object.class) return invokeObjectMethod(method, args);

        tracker.recordActivity(method);

        try
        {
            result = method.invoke(target, args);
        }
        catch(InvocationTargetException e)
        {
            throw e.getCause();
        }

        if(isClose(method) && target instanceof Connection) tracker.markClosed();
        if(method.getName().equals("unwrap")) return result;

        if(isJdbcObject(result) && !isTracked(result)) return wrap(tracker, result);

        return result;
    }

    /**
     * Handles equals, hashCode, and toString. These are deliberately not recorded as
     * activity: a pool scanning for leaks may call them on every tracked connection,
     * and that must not make idle connections look active.
     *
     * @param method The Object method invoked.
     * @param args The invocation arguments.
     * @return The method result.
     */
    private Object invokeObjectMethod(Method method, Object[] args)
    {
        Object other;

        if(method.getName().equals("equals") && args != null && args.length == 1)
        {
            other = args[0];

            if(isTracked(other)) other = ((TrackingHandler)Proxy.getInvocationHandler(other)).target;

            return target.equals(other);
        }

        if(method.getName().equals("hashCode")) return target.hashCode();

        return target.toString();
    }

    private static boolean isClose(Method method)
    {
        return method.getName().equals("close") && method.getParameterTypes().length == 0;
    }

    /**
     * Returns whether an object is a JDBC type that should be wrapped.
     *
     * @param result The object to check.
     * @return true if the object is a JDBC type, false otherwise.
     */
    private static boolean isJdbcObject(Object result)
    {
        return result instanceof Wrapper || result instanceof Savepoint || result instanceof Blob
                || result instanceof Clob || result instanceof Array || result instanceof Struct
                || result instanceof Ref || result instanceof SQLXML || result instanceof RowId;
    }

    /**
     * Returns whether an object is already a tracking wrapper.
     *
     * @param result The object to check.
     * @return true if the object is already wrapped, false otherwise.
     */
    private static boolean isTracked(Object result)
    {
        return result != null && Proxy.isProxyClass(result.getClass()) && Proxy.getInvocationHandler(result) instanceof TrackingHandler;
    }
}
