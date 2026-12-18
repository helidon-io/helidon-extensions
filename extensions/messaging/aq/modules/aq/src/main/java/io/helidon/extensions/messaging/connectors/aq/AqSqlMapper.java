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

package io.helidon.extensions.messaging.connectors.aq;

import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.NClob;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Struct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Session;

import io.helidon.messaging.MessagingException;

import oracle.jdbc.OracleArray;
import oracle.jdbc.OracleConnection;
import oracle.jdbc.OracleData;
import oracle.jdbc.OracleDataFactory;
import oracle.jms.AQjmsSession;
import oracle.jms.AdtMessage;
import oracle.sql.ORAData;
import oracle.xdb.XMLType;

/**
 * Converts Oracle ADT and XML payloads and manages their JDBC resources.
 */
final class AqSqlMapper {
    private AqSqlMapper() {
    }

    static OracleDataFactory adtFactory(int maxBodyBytes, int maxLobCharacters) {
        return (value, _) -> {
            try {
                Object detached = detach(value, maxBodyBytes, maxLobCharacters);
                if (!(detached instanceof AqAdt adt) || adt.kind() != AqAdt.Kind.STRUCT) {
                    throw new SQLException("AQ ADT payload must be an Oracle SQL object");
                }
                return new AdtData(adt);
            } catch (SQLException | RuntimeException failure) {
                // Let dequeue finish so the connector can apply the configured message failure policy.
                return new FailedAdtData(failure);
            }
        };
    }

    static Object read(AdtMessage adt) throws JMSException, SQLException {
        Object payload = adt.getAdtPayload();
        if (payload instanceof XMLType xml) {
            try {
                return AqXml.create(xml.getStringVal());
            } finally {
                xml.close();
            }
        }
        if (payload instanceof AdtData data) {
            return data.payload;
        }
        if (payload instanceof FailedAdtData data) {
            throw new AqMappingException("Cannot snapshot incoming AQ ADT payload", data.failure);
        }
        throw new MessagingException("Unsupported AQ ADT factory result: "
                                             + (payload == null ? "null" : payload.getClass().getName()));
    }

    static Message createAdt(Session session, Object entity) throws JMSException {
        if (!(entity instanceof AqAdt adt) || adt.kind() != AqAdt.Kind.STRUCT) {
            throw new MessagingException("AQ ADT payloads require an AqAdt SQL object");
        }
        AdtData data = new AdtData(adt);
        try {
            return aqSession(session).createORAMessage(data);
        } catch (JMSException | RuntimeException | Error failure) {
            data.releaseAfterFailure(failure);
            throw failure;
        }
    }

    static Message createXml(Session session, Object entity) throws JMSException, SQLException {
        String text = entity instanceof AqXml xml ? xml.text() : entity instanceof String string ? string : null;
        if (text == null) {
            throw new MessagingException("AQ XML payloads require AqXml or String");
        }
        AQjmsSession aq = aqSession(session);
        XMLType xml = XMLType.createXML(aq.getDBConnection(), text);
        try {
            return aq.createORAMessage((ORAData) xml);
        } catch (JMSException | RuntimeException e) {
            xml.close();
            throw e;
        }
    }

    static void release(AdtMessage adt) {
        try {
            Object payload = adt.getAdtPayload();
            if (payload instanceof XMLType xml) {
                xml.close();
            } else if (payload instanceof AdtData data) {
                data.release();
            }
        } catch (JMSException | SQLException e) {
            throw new MessagingException("Cannot release AQ payload resources", e);
        }
    }

    private static Object detach(Object value, int maxBodyBytes, int maxLobCharacters) throws SQLException {
        if (value == null) {
            return AqAdt.NullValue.INSTANCE;
        }
        if (value instanceof Struct struct) {
            return AqAdt.create(struct.getSQLTypeName(),
                                detachAttributes(struct.getAttributes(Map.of()), maxBodyBytes, maxLobCharacters));
        }
        if (value instanceof OracleArray array) {
            try (SqlResource _ = array::free) {
                return AqAdt.createArray(array.getSQLTypeName(),
                                         detachAttributes(array.getArray(Map.of()), maxBodyBytes, maxLobCharacters));
            }
        }
        if (value instanceof Blob blob) {
            try (SqlResource _ = blob::free) {
                long length = blob.length();
                AqValues.requireLength(length, maxBodyBytes, "max-body-bytes");
                return AqBlob.create(blob.getBytes(1, (int) length));
            }
        }
        if (value instanceof Clob clob) {
            try (SqlResource _ = clob::free) {
                long length = clob.length();
                AqValues.requireLength(length, maxLobCharacters, "max-lob-characters");
                String text = clob.getSubString(1, (int) length);
                return clob instanceof NClob ? AqClob.createNational(text) : AqClob.create(text);
            }
        }
        if (value instanceof SQLXML xml) {
            try (SqlResource _ = xml::free) {
                return AqXml.create(xml.getString());
            }
        }
        // AqAdt copies RAW attributes before the containing JDBC array is released.
        return value instanceof byte[] ? value : AqValues.sqlValue(value);
    }

    private static List<Object> detachAttributes(Object values, int maxBodyBytes, int maxLobCharacters) throws SQLException {
        List<Object> attributes = new ArrayList<>();
        Exception failure = null;
        for (int i = 0; i < java.lang.reflect.Array.getLength(values); i++) {
            try {
                attributes.add(detach(java.lang.reflect.Array.get(values, i), maxBodyBytes, maxLobCharacters));
            } catch (SQLException | RuntimeException e) {
                // Finish detaching siblings so their JDBC resources are released as well.
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure instanceof SQLException sql) {
            throw sql;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        return attributes;
    }

    private static Object attach(Object value, Connection connection, List<AutoCloseable> resources) throws SQLException {
        if (value instanceof AqAdt.NullValue) {
            return null;
        }
        if (value instanceof AqAdt adt) {
            List<Object> detached = adt.attributes();
            Object[] attributes = new Object[detached.size()];
            for (int i = 0; i < attributes.length; i++) {
                attributes[i] = attach(detached.get(i), connection, resources);
            }
            return switch (adt.kind()) {
                case STRUCT -> connection.createStruct(adt.typeName(), attributes);
                case ARRAY -> {
                    Array array = connection.unwrap(OracleConnection.class).createOracleArray(adt.typeName(), attributes);
                    resources.add(array::free);
                    yield array;
                }
            };
        }
        if (value instanceof AqXml xml) {
            XMLType nativeXml = XMLType.createXML(connection, xml.text());
            resources.add(nativeXml::close);
            return nativeXml;
        }
        if (value instanceof AqBlob blob) {
            Blob nativeBlob = connection.createBlob();
            resources.add(nativeBlob::free);
            nativeBlob.setBytes(1, blob.bytes());
            return nativeBlob;
        }
        if (value instanceof AqClob clob) {
            Clob nativeClob = clob.national() ? connection.createNClob() : connection.createClob();
            resources.add(nativeClob::free);
            nativeClob.setString(1, clob.text());
            return nativeClob;
        }
        // The enclosing AqAdt.attributes() snapshot already isolated mutable JDBC values.
        return value;
    }

    private static AQjmsSession aqSession(Session session) {
        if (session instanceof AQjmsSession aq) {
            return aq;
        }
        throw new MessagingException("Native AQ payloads require an Oracle AQ session");
    }

    private interface SqlResource extends AutoCloseable {
        @Override
        void close() throws SQLException;
    }

    private static final class FailedAdtData implements OracleData {
        private final Exception failure;

        private FailedAdtData(Exception failure) {
            this.failure = failure;
        }

        @Override
        public Object toJDBCObject(Connection connection) throws SQLException {
            throw new SQLException("Cannot map an unavailable AQ ADT payload", failure);
        }
    }

    private static final class AdtData implements OracleData {
        private final AqAdt payload;
        private final List<AutoCloseable> resources = new ArrayList<>();

        private AdtData(AqAdt payload) {
            this.payload = payload;
        }

        @Override
        public Object toJDBCObject(Connection connection) throws SQLException {
            try {
                return attach(payload, connection, resources);
            } catch (SQLException | RuntimeException | Error failure) {
                releaseAfterFailure(failure);
                throw failure;
            }
        }

        private void releaseAfterFailure(Throwable failure) {
            try {
                release();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        private void release() throws SQLException {
            SQLException failure = null;
            for (AutoCloseable resource : resources.reversed()) {
                try {
                    resource.close();
                } catch (Exception e) {
                    if (failure == null) {
                        failure = new SQLException("Cannot release AQ ADT resources", e);
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            resources.clear();
            if (failure != null) {
                throw failure;
            }
        }
    }
}
