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

import com.invirgance.convirgance.test.jdbc.TestConnection;
import com.invirgance.convirgance.test.jdbc.TestDatabase;
import com.invirgance.convirgance.test.jdbc.TestStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Collections;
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
 * Tests for {@link TrackedConnection}, using the JDBC test doubles from
 * convirgance-test.
 *
 * @author jbanes
 */
public class TrackedConnectionTest
{
    private static final String QUERY = "SELECT id, name FROM customers";

    private TestDatabase database;
    private TestConnection raw;
    private TrackedConnection tracker;
    private Connection connection;

    @BeforeEach
    public void setup() throws SQLException
    {
        database = new TestDatabase();
        database.register(QUERY, new String[] {"id", "name"}, Collections.singletonList(new Object[] {1, "Alice"}));

        raw = (TestConnection)database.getConnection();
        tracker = TrackedConnection.of(raw);
        connection = tracker.getConnection();
    }

    @Test
    public void testConnectionIsWrapped() throws SQLException
    {
        assertNotSame(raw, connection);
        assertTrue(connection.getAutoCommit());

        connection.setAutoCommit(false);

        assertFalse(raw.getAutoCommit());
    }

    @Test
    public void testStatementsAreWrapped() throws SQLException
    {
        Statement statement = connection.createStatement();
        ResultSet results = statement.executeQuery(QUERY);

        assertNotSame(raw.getCreatedStatements().get(0), statement);
        assertNotSame(rawStatement().getResultSet(), results);
    }

    @Test
    public void testPreparedStatementsAreWrapped() throws SQLException
    {
        PreparedStatement statement = connection.prepareStatement(QUERY);
        ResultSet results = statement.executeQuery();

        assertNotSame(raw.getCreatedStatements().get(0), statement);

        assertTrue(results.next());
        assertEquals("Alice", results.getString("name"));
        assertFalse(results.next());
    }

    @Test
    public void testResultSetsAreWrapped() throws SQLException
    {
        Statement statement = connection.createStatement();
        ResultSet results = statement.executeQuery(QUERY);
        ResultSetMetaData metadata = results.getMetaData();

        assertNotNull(metadata);
        assertEquals(2, metadata.getColumnCount());
        assertEquals("name", metadata.getColumnLabel(2));
    }

    @Test
    public void testObjectMethodsAreDelegated() throws SQLException
    {
        Statement statement = connection.createStatement();
        ResultSet results = statement.executeQuery(QUERY);
        ResultSetMetaData first = results.getMetaData();
        ResultSetMetaData second = results.getMetaData();

        assertTrue(connection.equals(raw));
        assertEquals(raw.hashCode(), connection.hashCode());
        assertEquals(raw.toString(), connection.toString());

        // Two wrappers around the same object should be equal
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }

    @Test
    public void testObjectMethodsDoNotResetIdleTime() throws Exception
    {
        Thread.sleep(250);

        connection.hashCode();
        connection.toString();
        connection.equals(raw);

        assertTrue(tracker.getIdleTime().toMillis() >= 200);
        assertNull(tracker.getLastMethod());
    }

    @Test
    public void testActivityResetsIdleTime() throws Exception
    {
        Statement statement = connection.createStatement();
        ResultSet results = statement.executeQuery(QUERY);

        assertFalse(tracker.isLeaked(Duration.ofMillis(200)));

        Thread.sleep(250);

        assertTrue(tracker.isLeaked(Duration.ofMillis(200)));
        assertTrue(tracker.getIdleTime().toMillis() >= 200);

        results.next();

        assertFalse(tracker.isLeaked(Duration.ofMillis(200)));
        assertTrue(tracker.getIdleTime().toMillis() < 100);
        assertTrue(tracker.getLastMethod().contains("next"));
    }

    @Test
    public void testConnectionActivityResetsIdleTime() throws Exception
    {
        Thread.sleep(250);

        assertTrue(tracker.isLeaked(Duration.ofMillis(200)));

        connection.getAutoCommit();

        assertFalse(tracker.isLeaked(Duration.ofMillis(200)));
        assertTrue(tracker.getLastMethod().contains("getAutoCommit"));
    }

    @Test
    public void testLastActivityIsRecorded() throws SQLException
    {
        long before = System.currentTimeMillis();

        connection.getAutoCommit();

        assertTrue(tracker.getLastActivity() >= before);
        assertTrue(tracker.getLastActivity() <= System.currentTimeMillis());
    }

    @Test
    public void testCloseIsTracked() throws SQLException
    {
        assertFalse(tracker.isClosed());
        assertFalse(raw.isClosed());

        connection.close();

        assertTrue(tracker.isClosed());
        assertTrue(raw.isClosed());
    }

    @Test
    public void testUnderlyingCloseIsDetected() throws SQLException
    {
        raw.close();

        assertTrue(tracker.isClosed());
    }

    @Test
    public void testStatementCloseDoesNotCloseConnection() throws SQLException
    {
        Statement statement = connection.createStatement();

        statement.close();

        assertTrue(rawStatement().isClosed());
        assertFalse(tracker.isClosed());
    }

    @Test
    public void testClosedConnectionIsNotLeaked() throws SQLException
    {
        connection.close();

        assertFalse(tracker.isLeaked(Duration.ofMillis(1)));
    }

    @Test
    public void testSqlExceptionPropagates() throws SQLException
    {
        Statement statement = connection.createStatement();
        SQLException failure;

        database.registerFailure("SELECT broken", new SQLException("boom"));

        failure = assertThrows(SQLException.class, () -> statement.executeQuery("SELECT broken"));

        assertEquals("boom", failure.getMessage());
    }

    @Test
    public void testUnregisteredQueryThrows() throws SQLException
    {
        Statement statement = connection.createStatement();

        assertThrows(SQLException.class, () -> statement.executeQuery("SELECT unknown"));
    }

    @Test
    public void testRuntimeExceptionPropagates()
    {
        assertThrows(UnsupportedOperationException.class, () -> connection.getMetaData());
    }

    @Test
    public void testClosedConnectionThrows() throws SQLException
    {
        connection.close();

        assertThrows(SQLException.class, () -> connection.commit());
        assertTrue(tracker.isClosed());
    }

    @Test
    public void testUnwrapReturnsRawConnection() throws SQLException
    {
        assertSame(raw, connection.unwrap(TestConnection.class));
        assertTrue(connection.isWrapperFor(Connection.class));
    }

    @Test
    public void testNullConnectionRejected()
    {
        assertThrows(IllegalArgumentException.class, () -> TrackedConnection.of(null));
    }

    private TestStatement rawStatement()
    {
        return (TestStatement)raw.getCreatedStatements().get(0);
    }
}
