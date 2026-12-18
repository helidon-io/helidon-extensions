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

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import javax.jms.BytesMessage;
import javax.jms.JMSException;
import javax.jms.MapMessage;
import javax.jms.ObjectMessage;
import javax.jms.Session;
import javax.jms.TextMessage;

import io.helidon.messaging.DeadLetterMessage;
import io.helidon.messaging.Message;
import io.helidon.messaging.MessageHeader;
import io.helidon.messaging.MessageHeaderValue;
import io.helidon.messaging.MessagingException;

import oracle.jms.AQjmsAgent;
import oracle.jms.AdtMessage;
import oracle.xdb.XMLType;

final class AqMessageMapper {
    private AqMessageMapper() {
    }

    static AqMessage<?> fromNative(javax.jms.Message message, AqRuntimeConfig config) {
        try {
            Object body = readBody(message, config);
            if (config.payloadConverter().isPresent()) {
                Object converted = config.payloadConverter().orElseThrow().fromPayload(body);
                body = AqValues.body(Objects.requireNonNull(converted, "AQ incoming payload converter result"));
            }
            AqValues.ObjectSnapshot serialized = message instanceof ObjectMessage && config.payloadConverter().isEmpty()
                    ? AqValues.serialize((Serializable) body) : null;
            return AqIncomingMessage.incoming(body, serialized, message, AqMessageMetadata.ReadMode.STRICT);
        } catch (JMSException | SQLException e) {
            throw new AqMappingException("Cannot snapshot incoming AQ message", e);
        }
    }

    static AqMessage<?> metadataOnly(javax.jms.Message message) {
        return AqIncomingMessage.incoming(null, null, message, AqMessageMetadata.ReadMode.BEST_EFFORT);
    }

    static javax.jms.Message toNative(Session session, Message<?> message, AqRuntimeConfig config) {
        AqMessageMetadata.Outgoing options = AqMessageMetadata.outgoing(message, config.payloadType());
        Message<?> original = message instanceof DeadLetterMessage<?> deadLetter ? deadLetter.originalMessage() : message;
        AqMessage<?> aq = original instanceof AqMessage<?> candidate ? candidate : null;
        AqIncomingMessage<?> incoming = original instanceof AqIncomingMessage<?> snapshot ? snapshot : null;
        Object entity = incoming == null ? original.entity()
                : incoming.bodyAvailable() ? incoming.entityForMapping(config.allowObjectMessages()) : null;
        if (entity != null && config.payloadConverter().isPresent()) {
            entity = Objects.requireNonNull(config.payloadConverter().orElseThrow().toPayload(entity),
                                            "AQ outgoing payload converter result");
        }
        javax.jms.Message result = null;
        try {
            result = incoming != null && incoming.objectBody() && config.payloadConverter().isEmpty()
                    ? createObject(session, entity, config) : createBody(session, entity, aq, config);
            options.applyTo(result);
            if (aq != null) {
                if (aq.correlationId().isPresent()) {
                    result.setJMSCorrelationID(aq.correlationId().orElseThrow());
                }
                if (aq.type().isPresent()) {
                    requireJmsHeaders(result);
                    result.setJMSType(aq.type().orElseThrow());
                }
                if (aq.replyTo().isPresent()) {
                    requireJmsHeaders(result);
                    String destination = aq.replyTo().orElseThrow();
                    result.setJMSReplyTo(aq.replyToType() == AqDestinationType.TOPIC
                                                 ? session.createTopic(destination) : session.createQueue(destination));
                }
                if (aq.replyToAgent().isPresent()) {
                    requireJmsHeaders(result);
                    AqRecipient agent = aq.replyToAgent().orElseThrow();
                    result.setJMSReplyTo(new AQjmsAgent(agent.name().orElse(null),
                                                       agent.address().orElse(null),
                                                       agent.protocol()));
                }
            }
            Message<?> propertySource = config.payloadType() == AqPayloadType.JMS ? message : original;
            Map<String, Object> properties = properties(propertySource, aq);
            if (!properties.isEmpty()) {
                requireJmsHeaders(result);
                for (Map.Entry<String, Object> entry : properties.entrySet()) {
                    setProperty(result, entry.getKey(), entry.getValue());
                }
            }
            return result;
        } catch (JMSException | SQLException | RuntimeException e) {
            if (result != null) {
                try {
                    releaseNative(result);
                } catch (RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            if (e instanceof MessagingException messagingException) {
                throw messagingException;
            }
            if (e instanceof JMSException || e instanceof SQLException) {
                throw new AqMappingException(e);
            }
            throw new MessagingException("Cannot map outgoing AQ message", e);
        }
    }

    static Object payloadFactory(AqRuntimeConfig config) {
        return switch (config.payloadType()) {
            case JMS -> null;
            case XML -> XMLType.getORADataFactory();
            case ADT -> AqSqlMapper.adtFactory(config.receive().maxBodyBytes(), config.receive().maxLobCharacters());
        };
    }

    static void releaseNative(javax.jms.Message message) {
        if (message instanceof AdtMessage adt) {
            AqSqlMapper.release(adt);
        }
    }

    private static Object readBody(javax.jms.Message message, AqRuntimeConfig config) throws JMSException, SQLException {
        if (message instanceof AdtMessage adt) {
            return AqSqlMapper.read(adt);
        }
        if (message instanceof TextMessage text) {
            return Objects.requireNonNull(text.getText(), "AQ text body");
        }
        if (message instanceof BytesMessage bytes) {
            long length = bytes.getBodyLength();
            AqValues.requireLength(length, config.receive().maxBodyBytes(), "max-body-bytes");
            byte[] result = new byte[(int) length];
            byte[] chunk = new byte[Math.min(8192, result.length)];
            int offset = 0;
            bytes.reset();
            while (offset < result.length) {
                int requested = Math.min(chunk.length, result.length - offset);
                int read = bytes.readBytes(chunk, requested);
                if (read <= 0 || read > requested) {
                    throw new MessagingException("AQ bytes payload does not match its declared length");
                }
                System.arraycopy(chunk, 0, result, offset, read);
                offset += read;
            }
            return result;
        }
        if (message instanceof MapMessage map) {
            Map<String, Object> values = new LinkedHashMap<>();
            Enumeration<?> names = map.getMapNames();
            while (names.hasMoreElements()) {
                Object key = names.nextElement();
                if (!(key instanceof String name) || name.isEmpty()) {
                    throw new MessagingException("AQ map payload has an invalid key");
                }
                values.put(name, AqValues.mapValue(map.getObject(name)));
            }
            return Collections.unmodifiableMap(values);
        }
        if (message instanceof ObjectMessage object) {
            requireObjectMessages(config);
            return Objects.requireNonNull(object.getObject(), "AQ object body");
        }
        throw new MessagingException("Unsupported AQ message type: " + message.getClass().getName());
    }

    private static javax.jms.Message createBody(Session session, Object entity, AqMessage<?> original, AqRuntimeConfig config)
            throws JMSException, SQLException {
        if (entity == null) {
            if (config.payloadType() != AqPayloadType.JMS) {
                throw new MessagingException("An unavailable AQ body cannot be sent to a typed ADT or XML queue");
            }
            return session.createMessage();
        }
        if (config.payloadType() == AqPayloadType.ADT) {
            return AqSqlMapper.createAdt(session, entity);
        }
        if (config.payloadType() == AqPayloadType.XML) {
            return AqSqlMapper.createXml(session, entity);
        }
        if (entity instanceof String text) {
            return session.createTextMessage(text);
        }
        if (entity instanceof byte[] bytes) {
            BytesMessage result = session.createBytesMessage();
            // Only AQ envelopes guarantee a fresh array on each entity read.
            result.writeBytes(original != null && config.payloadConverter().isEmpty() ? bytes : bytes.clone());
            return result;
        }
        if (entity instanceof ByteBuffer buffer) {
            byte[] bytes = new byte[buffer.remaining()];
            buffer.duplicate().get(bytes);
            BytesMessage result = session.createBytesMessage();
            result.writeBytes(bytes);
            return result;
        }
        if (entity instanceof Map<?, ?> map) {
            MapMessage result = session.createMapMessage();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String name) || name.isEmpty()) {
                    throw new MessagingException("AQ map payload keys must be non-empty strings");
                }
                result.setObject(name, AqValues.mapValue(entry.getValue()));
            }
            return result;
        }
        if (entity instanceof Serializable serializable) {
            return createObject(session, serializable, config);
        }
        throw new MessagingException("Unsupported AQ payload: " + entity.getClass().getName());
    }

    private static javax.jms.Message createObject(Session session, Object entity, AqRuntimeConfig config) throws JMSException {
        requireObjectMessages(config);
        if (config.payloadType() != AqPayloadType.JMS || !(entity instanceof Serializable serializable)) {
            throw new MessagingException("AQ object payloads require a JMS-compatible destination and Serializable entity");
        }
        return session.createObjectMessage(serializable);
    }

    private static Map<String, Object> properties(Message<?> message, AqMessage<?> original) {
        if (message == original) {
            return original.properties();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (MessageHeader header : message.headers()) {
            String name = AqValues.propertyName(header.name());
            if (result.containsKey(name)) {
                throw new MessagingException("AQ properties do not support duplicate header: " + name);
            }
            result.put(name, portableProperty(name, header.value()));
        }
        if (original != null) {
            // JMS dead letters can replace headers. Preserve native types only for unchanged values.
            original.properties().forEach((name, value) -> {
                if (Objects.equals(original.headers().last(name), message.headers().last(name))) {
                    result.put(name, value);
                }
            });
        }
        return result;
    }

    private static Object portableProperty(String name, MessageHeaderValue value) {
        Object result;
        if (value instanceof MessageHeaderValue.TextValue text) {
            if (name.equals("JMSXGroupSeq")) {
                try {
                    result = Integer.parseInt(text.value());
                } catch (NumberFormatException e) {
                    throw new MessagingException("Invalid AQ grouping property: " + name, e);
                }
            } else {
                result = text.value();
            }
        } else if (value instanceof MessageHeaderValue.BooleanValue bool) {
            result = bool.value();
        } else if (value instanceof MessageHeaderValue.IntegerValue number) {
            try {
                if (name.equals("JMSXGroupSeq")) {
                    result = number.value().intValueExact();
                } else {
                    result = number.value().longValueExact();
                }
            } catch (ArithmeticException e) {
                throw new MessagingException("AQ integer property exceeds its supported range: " + name, e);
            }
        } else if (value instanceof MessageHeaderValue.Float32Value number) {
            result = number.value();
        } else if (value instanceof MessageHeaderValue.Float64Value number) {
            result = number.value();
        } else {
            throw new MessagingException("Unsupported AQ portable header value: " + name);
        }
        return AqValues.property(name, result);
    }

    private static void setProperty(javax.jms.Message message, String name, Object value) throws JMSException {
        if (name.equals("JMSXGroupID")) {
            message.setStringProperty(name, (String) value);
        } else if (name.equals("JMSXGroupSeq")) {
            message.setIntProperty(name, (Integer) value);
        } else {
            message.setObjectProperty(name, value);
        }
    }

    private static void requireJmsHeaders(javax.jms.Message message) {
        if (message instanceof AdtMessage) {
            throw new MessagingException("Native AQ ADT/XML payloads do not support JMS type, reply-to, or user properties");
        }
    }

    private static void requireObjectMessages(AqRuntimeConfig config) {
        if (!config.allowObjectMessages()) {
            throw new MessagingException("AQ ObjectMessage is disabled; enable allow-object-messages only for trusted data");
        }
    }
}
