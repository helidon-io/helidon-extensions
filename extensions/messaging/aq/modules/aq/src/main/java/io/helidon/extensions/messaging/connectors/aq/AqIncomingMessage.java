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

import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.Queue;
import javax.jms.Topic;

import io.helidon.messaging.MessageHeaders;
import io.helidon.messaging.MessageMetadata;
import io.helidon.messaging.MessagingException;

import oracle.jms.AQjmsAgent;
import oracle.jms.AQjmsDestination;
import oracle.jms.AQjmsMessage;
import oracle.jms.AdtMessage;

/**
 * Detached received message, including metadata retained after a payload mapping failure.
 */
final class AqIncomingMessage<T> implements AqMessage<T> {
    private final Object entity;
    private final AqValues.ObjectSnapshot serializedEntity;
    private final boolean bodyAvailable;
    private final Map<String, Object> properties;
    private final MessageHeaders headers;
    private final MessageMetadata localMetadata;
    private final Optional<String> messageId;
    private final Optional<String> correlationId;
    private final Optional<String> type;
    private final ReplyTo replyTo;
    private final OptionalLong timestamp;
    private final OptionalLong expiration;
    private final OptionalInt priority;
    private final OptionalInt deliveryMode;
    private final Optional<Boolean> redelivered;
    private final OptionalInt attempts;
    private final Optional<AqRecipient> sender;

    private AqIncomingMessage(Object entity, AqValues.ObjectSnapshot serializedEntity,
                              Message message, AqMessageMetadata.ReadMode mode) {
        Objects.requireNonNull(message);
        this.properties = mode.properties(message);
        this.entity = serializedEntity == null ? entity : null;
        this.serializedEntity = serializedEntity;
        this.bodyAvailable = mode == AqMessageMetadata.ReadMode.STRICT;
        this.headers = AqValues.headers(this.properties);
        this.localMetadata = mode.snapshot(message);
        this.messageId = Optional.ofNullable(mode.read(message, Message::getJMSMessageID, null));
        this.correlationId = Optional.ofNullable(mode.read(message, Message::getJMSCorrelationID, null));
        if (message instanceof AdtMessage) {
            this.type = Optional.empty();
            this.replyTo = ReplyTo.NONE;
        } else {
            this.type = Optional.ofNullable(mode.read(message, Message::getJMSType, null));
            this.replyTo = mode.read(message, m -> replyTo(m.getJMSReplyTo()), ReplyTo.NONE);
        }
        this.timestamp = mode.read(message, m -> OptionalLong.of(m.getJMSTimestamp()), OptionalLong.empty());
        this.expiration = mode.read(message, m -> OptionalLong.of(m.getJMSExpiration()), OptionalLong.empty());
        this.priority = mode.read(message, m -> OptionalInt.of(m.getJMSPriority()), OptionalInt.empty());
        this.deliveryMode = mode.read(message, m -> OptionalInt.of(m.getJMSDeliveryMode()), OptionalInt.empty());
        this.redelivered = mode.read(message, m -> Optional.of(m.getJMSRedelivered()), Optional.empty());
        if (message instanceof AQjmsMessage aq) {
            this.attempts = mode.read(aq, m -> OptionalInt.of(m.getAttempts()), OptionalInt.empty());
            this.sender = mode.read(aq, m -> sender(m.getSenderID()), Optional.empty());
        } else {
            this.attempts = OptionalInt.empty();
            this.sender = Optional.empty();
        }
    }

    static AqIncomingMessage<?> incoming(Object detachedBody, AqValues.ObjectSnapshot serialized,
                                         Message message, AqMessageMetadata.ReadMode mode) {
        return new AqIncomingMessage<>(detachedBody, serialized, message, mode);
    }

    @Override
    @SuppressWarnings("unchecked")
    public T entity() {
        if (!bodyAvailable) {
            throw new MessagingException("AQ message body is unavailable");
        }
        return (T) (serializedEntity == null ? AqValues.body(entity) : serializedEntity.restore());
    }

    @Override
    public MessageHeaders headers() {
        return headers;
    }

    @Override
    public MessageMetadata localMetadata() {
        return localMetadata;
    }

    @Override
    public boolean bodyAvailable() {
        return bodyAvailable;
    }

    @Override
    public Optional<String> messageId() {
        return messageId;
    }

    @Override
    public Optional<String> correlationId() {
        return correlationId;
    }

    @Override
    public Optional<String> type() {
        return type;
    }

    @Override
    public Optional<String> replyTo() {
        return replyTo.name();
    }

    @Override
    public Optional<AqRecipient> replyToAgent() {
        return replyTo.agent();
    }

    @Override
    public AqDestinationType replyToType() {
        return replyTo.type();
    }

    @Override
    public OptionalLong timestamp() {
        return timestamp;
    }

    @Override
    public OptionalLong expiration() {
        return expiration;
    }

    @Override
    public OptionalInt priority() {
        return priority;
    }

    @Override
    public OptionalInt deliveryMode() {
        return deliveryMode;
    }

    @Override
    public Optional<Boolean> redelivered() {
        return redelivered;
    }

    @Override
    public OptionalInt attempts() {
        return attempts;
    }

    @Override
    public Optional<AqRecipient> sender() {
        return sender;
    }

    @Override
    public Map<String, Object> properties() {
        return properties;
    }

    Object entityForMapping(boolean allowObjectMessages) {
        if (serializedEntity != null && !allowObjectMessages) {
            throw new MessagingException("AQ ObjectMessage is disabled; enable allow-object-messages only for trusted data");
        }
        return entity();
    }

    boolean objectBody() {
        return serializedEntity != null;
    }

    private static ReplyTo replyTo(Destination destination) throws JMSException {
        if (destination == null) {
            return ReplyTo.NONE;
        }
        if (destination instanceof AQjmsDestination aq) {
            // Oracle destinations implement both Queue and Topic; only the matching name accessor returns a value.
            var name = Optional.of(aq.getCompleteName());
            var type = aq.getQueueName() == null ? AqDestinationType.TOPIC : AqDestinationType.QUEUE;
            return new ReplyTo(name, type, Optional.empty());
        }
        if (destination instanceof Queue queue) {
            return new ReplyTo(Optional.of(queue.getQueueName()), AqDestinationType.QUEUE, Optional.empty());
        }
        if (destination instanceof Topic topic) {
            return new ReplyTo(Optional.of(topic.getTopicName()), AqDestinationType.TOPIC, Optional.empty());
        }
        if (destination instanceof AQjmsAgent agent) {
            return new ReplyTo(Optional.empty(), AqDestinationType.QUEUE, sender(agent));
        }
        throw new MessagingException("Unsupported AQ reply-to destination");
    }

    private static Optional<AqRecipient> sender(AQjmsAgent sender) {
        if (sender == null) {
            return Optional.empty();
        }
        try {
            if (sender.getName() == null && sender.getAddress() == null) {
                return Optional.empty();
            }
            AqRecipient.Builder builder = AqRecipient.builder().protocol(sender.getProtocol());
            if (sender.getName() != null) {
                builder.name(sender.getName());
            }
            if (sender.getAddress() != null) {
                builder.address(sender.getAddress());
            }
            return Optional.of(builder.build());
        } catch (SQLException e) {
            throw new MessagingException("Cannot snapshot AQ sender", e);
        }
    }

    private record ReplyTo(Optional<String> name, AqDestinationType type, Optional<AqRecipient> agent) {
        private static final ReplyTo NONE = new ReplyTo(Optional.empty(), AqDestinationType.QUEUE, Optional.empty());
    }
}
