/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.extensions.messaging.tests.aq;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.helidon.extensions.messaging.connectors.aq.AqConnectionConfig;

import oracle.jdbc.pool.OracleDataSource;

final class AqDatabase implements AutoCloseable {
    private static final String SCHEMA_PASSWORD = "AqTestSchema176";

    private final OracleDataSource administrator;
    private final OracleDataSource dataSource;
    private final String schema;

    private AqDatabase(OracleDataSource administrator, OracleDataSource dataSource, String schema) {
        this.administrator = administrator;
        this.dataSource = dataSource;
        this.schema = schema;
    }

    static AqDatabase create() throws SQLException, IOException {
        String schema = "AQ176_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);
        String url = Objects.requireNonNull(System.getProperty("aq.test.url"));
        OracleDataSource administrator = dataSource(url,
                                                    System.getProperty("aq.test.user", "system"),
                                                    Objects.requireNonNull(System.getProperty("aq.test.password")));
        AqDatabase database = new AqDatabase(administrator, dataSource(url, schema, SCHEMA_PASSWORD), schema);
        boolean created = false;
        try {
            try (Connection connection = administrator.getConnection(); var statement = connection.createStatement()) {
                statement.execute("CREATE USER " + schema + " IDENTIFIED BY " + SCHEMA_PASSWORD);
                created = true;
                statement.execute("GRANT CONNECT, RESOURCE, AQ_ADMINISTRATOR_ROLE, AQ_USER_ROLE, UNLIMITED TABLESPACE TO " + schema);
                statement.execute("GRANT EXECUTE ON SYS.DBMS_AQ TO " + schema);
                statement.execute("GRANT EXECUTE ON SYS.DBMS_AQADM TO " + schema);
            }
            database.initialize("/schema.sql");
            if (Boolean.getBoolean("aq.test.xml")) {
                database.initialize("/xml-schema.sql");
            }
            return database;
        } catch (SQLException | IOException e) {
            if (created) {
                try {
                    database.close();
                } catch (SQLException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
    }

    DataSource dataSource() {
        return dataSource;
    }

    AqConnectionConfig connection() throws SQLException {
        return AqConnectionConfig.builder().url(dataSource.getURL()).username(schema).password(SCHEMA_PASSWORD).build();
    }

    String schema() {
        return schema;
    }

    void awaitDequeue() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Connection connection = administrator.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM V$SESSION WHERE USERNAME = ? AND STATUS <> 'KILLED' "
                             + "AND STATE = 'WAITING' AND EVENT LIKE '%AQ:%'")) {
            statement.setString(1, schema);
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery()) {
                    result.next();
                    if (result.getInt(1) > 0) {
                        return;
                    }
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
        }
        throw new AssertionError("AQ source did not enter the database dequeue wait");
    }

    void killDequeueAndAwaitRollback() throws SQLException, InterruptedException {
        try (Connection connection = administrator.getConnection();
             var query = connection.prepareStatement("SELECT s.sid, s.serial#, t.xid FROM v$session s "
                                                             + "JOIN v$transaction t ON t.addr = s.taddr "
                                                             + "WHERE s.username = ? AND s.status <> 'KILLED'")) {
            query.setString(1, schema);
            String session;
            byte[] transaction;
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new AssertionError("Expected the uncommitted AQ dequeue transaction");
                }
                session = rows.getInt(1) + "," + rows.getInt(2);
                transaction = rows.getBytes(3);
                if (rows.next()) {
                    throw new AssertionError("Cannot identify the dequeue among multiple active AQ transactions");
                }
            }
            if (!killSession(connection, session)) {
                throw new AssertionError("The dequeue session disappeared before termination: " + session);
            }
            // Oracle can mark a session for termination before undoing its work.
            try (var active = connection.prepareStatement("SELECT 1 FROM v$transaction WHERE xid = ?")) {
                active.setBytes(1, transaction);
                long started = System.nanoTime();
                do {
                    try (var rows = active.executeQuery()) {
                        if (!rows.next()) {
                            return;
                        }
                    }
                    TimeUnit.MILLISECONDS.sleep(20);
                } while (System.nanoTime() - started < TimeUnit.SECONDS.toNanos(20));
            }
            throw new AssertionError("Oracle did not roll back the dequeue for session " + session);
        }
    }

    int killSessions() throws SQLException {
        int killed = 0;
        try (Connection connection = administrator.getConnection()) {
            // Only target the original sessions. A reconnect can start before this loop finishes.
            for (String session : liveSessions(connection)) {
                if (killSession(connection, session)) {
                    killed++;
                }
            }
        }
        return killed;
    }

    @Override
    public void close() throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        try (Connection connection = administrator.getConnection(); var statement = connection.createStatement()) {
            SQLException transformationFailure = null;
            try {
                dropTransformations(connection);
            } catch (SQLException failure) {
                transformationFailure = failure;
            }
            while (true) {
                try {
                    statement.execute("DROP USER " + schema + " CASCADE");
                    break;
                } catch (SQLException failure) {
                    // A cancelled JDBC read closes its socket before the server finishes its pending dequeue.
                    if (failure.getErrorCode() != 1940 || System.nanoTime() >= deadline) {
                        if (transformationFailure != null && transformationFailure != failure) {
                            failure.addSuppressed(transformationFailure);
                        }
                        throw failure;
                    }
                    try {
                        TimeUnit.MILLISECONDS.sleep(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        SQLException interrupted = new SQLException("Interrupted while removing AQ test schema", e);
                        interrupted.addSuppressed(failure);
                        throw interrupted;
                    }
                }
            }
            if (transformationFailure != null) {
                throw transformationFailure;
            }
        }
    }

    private List<String> liveSessions(Connection connection) throws SQLException {
        List<String> sessions = new ArrayList<>();
        try (var query = connection.prepareStatement(
                "SELECT SID, SERIAL# FROM V$SESSION WHERE USERNAME = ? AND STATUS <> 'KILLED'")) {
            query.setString(1, schema);
            try (var result = query.executeQuery()) {
                while (result.next()) {
                    sessions.add(result.getInt(1) + "," + result.getInt(2));
                }
            }
        }
        return sessions;
    }

    private boolean killSession(Connection connection, String session) throws SQLException {
        try (var statement = connection.createStatement()) {
            try {
                statement.execute("ALTER SYSTEM KILL SESSION '" + session + "' IMMEDIATE");
                return true;
            } catch (SQLException e) {
                if (e.getErrorCode() == 31) {
                    return true; // Oracle marked the session for termination.
                }
                // Oracle Free can also report ORA-00026 for a session that disappeared after selection.
                if (e.getErrorCode() == 30 || (e.getErrorCode() == 26 && sessionDisappeared(connection, session, e))) {
                    return false;
                }
                throw e;
            }
        }
    }

    private boolean sessionDisappeared(Connection connection, String session, SQLException failure) throws SQLException {
        try {
            return !liveSessions(connection).contains(session);
        } catch (SQLException | RuntimeException recheckFailure) {
            if (recheckFailure != failure) {
                failure.addSuppressed(recheckFailure);
            }
            throw failure;
        }
    }

    private static OracleDataSource dataSource(String url, String user, String password) throws SQLException {
        OracleDataSource result = new OracleDataSource();
        result.setURL(url);
        result.setUser(user);
        result.setPassword(password);
        return result;
    }

    private void initialize(String resource) throws SQLException, IOException {
        String script;
        try (var input = Objects.requireNonNull(AqDatabase.class.getResourceAsStream(resource))) {
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : script.split("(?m)^/\\s*$")) {
                if (!sql.isBlank()) {
                    statement.execute(sql.strip());
                }
            }
        }
    }

    private void dropTransformations(Connection connection) throws SQLException {
        SQLException failure = null;
        try (var statement = connection.prepareCall("BEGIN DBMS_TRANSFORM.DROP_TRANSFORMATION(?, ?); END;")) {
            for (String name : List.of("AQ_EVENT_UPPER", "AQ_EVENT_TO_TARGET")) {
                statement.setString(1, schema);
                statement.setString(2, name);
                try {
                    statement.execute();
                } catch (SQLException error) {
                    if (error.getErrorCode() != 24185) {
                        if (failure == null) {
                            failure = error;
                        } else {
                            failure.addSuppressed(error);
                        }
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
