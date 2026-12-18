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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

import javax.jms.Connection;
import javax.jms.ConnectionFactory;
import javax.jms.DeliveryMode;
import javax.jms.JMSException;
import javax.sql.DataSource;

import io.helidon.common.Size;

/**
 * Effective channel settings, kept out of the public configuration API.
 * The destination identifies the direct queue or the JNDI lookup name when JNDI settings are present.
 */
record AqRuntimeConfig(String channelName,
                       String destination,
                       Optional<String> schema,
                       Optional<AqJndiConfig> jndi,
                       AqDestinationType destinationType,
                       AqPayloadType payloadType,
                       Optional<AqPayloadConverter> payloadConverter,
                       Source source,
                       Optional<String> clientId,
                       boolean transacted,
                       boolean allowObjectMessages,
                       Duration closeTimeout,
                       AqReconnectConfig reconnect,
                       Direction direction) {
    static AqRuntimeConfig incoming(AqConnectorConfig defaults, AqIncomingConfig channel) {
        AqDestinationType destinationType = destinationType(defaults, channel);
        Optional<String> selector = inherit(channel.messageSelector(), defaults.messageSelector());
        Optional<String> subscription = channel.subscriptionName();
        if (subscription.isEmpty() && !channel.durable().equals(Optional.of(false))) {
            subscription = defaults.subscriptionName();
        }
        Optional<String> recipient = inherit(channel.recipientName(), defaults.recipientName());
        boolean durable = inherit(channel.durable(), defaults.durable()).orElse(false);
        boolean noLocal = inherit(channel.noLocal(), defaults.noLocal()).orElse(false);
        Duration receiveTimeout = inherit(channel.receiveTimeout(), defaults.receiveTimeout()).orElse(Duration.ofMillis(100));
        int maxBodyBytes = inherit(channel.maxBodyBytes(), defaults.maxBodyBytes())
                .map(AqRuntimeConfig::requireBodyBytes)
                .orElse(1_048_576);
        int maxLobCharacters = inherit(channel.maxLobCharacters(), defaults.maxLobCharacters()).orElse(1_048_576);
        requireNonBlank("message-selector", selector);
        requireNonBlank("subscription-name", subscription);
        requireNonBlank("recipient-name", recipient);
        requireMillis("receive-timeout", receiveTimeout, false);
        if (maxLobCharacters < 1) {
            throw new IllegalArgumentException("max-lob-characters must be greater than zero");
        }
        if (destinationType == AqDestinationType.QUEUE
                && (durable || noLocal || subscription.isPresent() || recipient.isPresent())) {
            throw new IllegalArgumentException("AQ subscriptions, recipient-name, and no-local require destination-type TOPIC");
        }
        if (durable && subscription.isEmpty()) {
            throw new IllegalArgumentException("A durable AQ subscription requires subscription-name");
        }
        if (!durable && subscription.isPresent()) {
            throw new IllegalArgumentException("subscription-name requires durable=true");
        }
        if (durable && recipient.isPresent()) {
            throw new IllegalArgumentException("recipient-name and durable subscriptions are mutually exclusive");
        }
        if (recipient.isPresent() && noLocal) {
            throw new IllegalArgumentException("no-local cannot be combined with recipient-name");
        }
        var receive = new Receive(selector, durable, subscription, recipient, noLocal, maxBodyBytes, maxLobCharacters,
                                  receiveTimeout);
        return create(channel.channelName(), defaults, channel, destinationType, receive);
    }

    static AqRuntimeConfig outgoing(AqConnectorConfig defaults, AqOutgoingConfig channel) {
        Duration timeToLive = inherit(channel.timeToLive(), defaults.timeToLive()).orElse(Duration.ZERO);
        Optional<String> transformation = inherit(channel.enqueueTransformation(), defaults.enqueueTransformation())
                .filter(AqEnqueueTransformationConfig::enabled)
                .flatMap(AqEnqueueTransformationConfig::name);
        int deliveryMode = inherit(channel.deliveryMode(), defaults.deliveryMode()).orElse(DeliveryMode.PERSISTENT);
        int priority = inherit(channel.priority(), defaults.priority()).orElse(4);
        requireMillis("time-to-live", timeToLive, true);
        // The Oracle AQ JDBC enqueue path narrows milliseconds to an int before converting to seconds.
        if (timeToLive.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("time-to-live must not exceed 2147483647 milliseconds");
        }
        if (deliveryMode != DeliveryMode.PERSISTENT && deliveryMode != DeliveryMode.NON_PERSISTENT) {
            throw new IllegalArgumentException("delivery-mode must be 1 (nonpersistent) or 2 (persistent)");
        }
        if (priority < 0 || priority > 9) {
            throw new IllegalArgumentException("priority must be between 0 and 9");
        }
        var send = new Send(deliveryMode, priority, timeToLive, transformation);
        return create(channel.channelName(), defaults, channel, destinationType(defaults, channel), send);
    }

    boolean incoming() {
        return direction instanceof Receive;
    }

    Receive receive() {
        if (direction instanceof Receive receive) {
            return receive;
        }
        throw new IllegalStateException("Outgoing AQ channel " + channelName + " has no receive settings");
    }

    Send send() {
        if (direction instanceof Send send) {
            return send;
        }
        throw new IllegalStateException("Incoming AQ channel " + channelName + " has no send settings");
    }

    @Override
    public String toString() {
        return "AqRuntimeConfig[channelName=" + channelName + ", destination=" + destination
                + ", destinationType=" + destinationType + ", payloadType=" + payloadType + "]";
    }

    private static AqRuntimeConfig create(String channelName,
                                          AqConnectorConfig defaults,
                                          AqChannelOptions channel,
                                          AqDestinationType destinationType,
                                          Direction direction) {
        Objects.requireNonNull(channelName);
        requireNonBlank("channel-name", Optional.of(channelName));
        Optional<Source> defaultSource = source(defaults);
        Optional<Source> channelSource = source(channel);
        validateDestination(defaults);
        validateDestination(channel);
        Source source = inherit(channelSource, defaultSource).orElseThrow(() ->
                new IllegalArgumentException("AQ connection source is required for channel " + channelName
                                                     + ": configure connection, data-source, connection-factory, "
                                                     + "or supply a DataSource or ConnectionFactory"));
        boolean directOverride = channel.destination().isPresent() || channel.schema().isPresent();
        Optional<AqJndiConfig> jndi = directOverride ? Optional.empty() : inherit(channel.jndi(), defaults.jndi());
        // Validation excludes direct names and schemas at any scope that supplies JNDI settings.
        String destination = jndi.map(AqJndiConfig::destination).or(channel::destination).or(defaults::destination)
                .orElseThrow(() -> new IllegalArgumentException("AQ destination is required for channel " + channelName));
        Optional<String> schema = jndi.isPresent() ? Optional.empty() : inherit(channel.schema(), defaults.schema());
        Optional<String> clientId = inherit(channel.clientId(), defaults.clientId());
        Duration closeTimeout = inherit(channel.closeTimeout(), defaults.closeTimeout()).orElse(Duration.ofSeconds(10));
        AqReconnectConfig reconnect = inherit(channel.reconnect(), defaults.reconnect()).orElseGet(AqReconnectConfig::create);
        requireNonBlank("client-id", clientId);
        requireMillis("close-timeout", closeTimeout, false);
        return new AqRuntimeConfig(channelName,
                                   destination,
                                   schema,
                                   jndi,
                                   destinationType,
                                   inherit(channel.payloadType(), defaults.payloadType()).orElse(AqPayloadType.JMS),
                                   inherit(channel.payloadConverter(), defaults.payloadConverter()),
                                   source,
                                   clientId,
                                   inherit(channel.transacted(), defaults.transacted()).orElse(true),
                                   inherit(channel.allowObjectMessages(), defaults.allowObjectMessages()).orElse(false),
                                   closeTimeout,
                                   reconnect,
                                   direction);
    }

    private static AqDestinationType destinationType(AqConnectorConfig defaults, AqChannelOptions channel) {
        return inherit(channel.destinationType(), defaults.destinationType()).orElse(AqDestinationType.QUEUE);
    }

    private static <T> Optional<T> inherit(Optional<T> channel, Optional<T> defaults) {
        return channel.or(() -> defaults);
    }

    private static int requireBodyBytes(Size size) {
        try {
            long bytes = size.toBytes();
            if (bytes < 1 || bytes > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("max-body-bytes must be between 1 and " + Integer.MAX_VALUE + " bytes");
            }
            return (int) bytes;
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("max-body-bytes must be between 1 and " + Integer.MAX_VALUE + " bytes", e);
        }
    }

    private static Optional<Source> source(AqChannelOptions options) {
        var sources = new ArrayList<Source>(1);
        options.dataSource().ifPresent(it -> sources.add(new SuppliedDataSource(it)));
        options.dataSourceName().ifPresent(it -> sources.add(new NamedDataSource(it)));
        options.connectionFactory().ifPresent(it -> sources.add(new SuppliedFactory(it)));
        options.connectionFactoryName().ifPresent(it -> sources.add(new NamedFactory(it)));
        options.connection().ifPresent(it -> sources.add(new Direct(it)));
        if (sources.size() > 1) {
            throw new IllegalArgumentException("AQ data source, connection factory, registry names, and direct connection "
                                                       + "are mutually exclusive");
        }
        requireNonBlank("data-source", options.dataSourceName());
        requireNonBlank("connection-factory", options.connectionFactoryName());
        return sources.isEmpty() ? Optional.empty() : Optional.of(sources.getFirst());
    }

    private static void validateDestination(AqChannelOptions options) {
        if (options.jndi().isPresent() && (options.destination().isPresent() || options.schema().isPresent())) {
            throw new IllegalArgumentException("AQ JNDI settings and direct destination or schema are mutually exclusive");
        }
        requireNonBlank("destination", options.destination());
        requireNonBlank("schema", options.schema());
    }

    private static void requireNonBlank(String name, Optional<String> value) {
        value.ifPresent(it -> {
            if (it.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
        });
    }

    private static void requireMillis(String name, Duration duration, boolean zeroAllowed) {
        try {
            long millis = duration.toMillis();
            if (duration.isNegative() || (!zeroAllowed && millis < 1)
                    || (zeroAllowed && !duration.isZero() && millis == 0)) {
                throw new IllegalArgumentException(name + " must be " + (zeroAllowed ? "zero or " : "")
                                                           + "at least one millisecond");
            }
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(name + " is too large", e);
        }
    }

    private sealed interface Direction {
    }

    sealed interface Source {
        default Connection createConnection(ConnectionFactory factory) throws JMSException {
            return factory.createConnection();
        }
    }

    record Receive(Optional<String> messageSelector,
                   boolean durable,
                   Optional<String> subscriptionName,
                   Optional<String> recipientName,
                   boolean noLocal,
                   int maxBodyBytes,
                   int maxLobCharacters,
                   Duration receiveTimeout) implements Direction {
    }

    record Send(int deliveryMode, int priority, Duration timeToLive, Optional<String> enqueueTransformation)
            implements Direction {
    }

    record Direct(AqConnectionConfig connection) implements Source {
        @Override
        public Connection createConnection(ConnectionFactory factory) throws JMSException {
            return connection.username().isPresent()
                    ? factory.createConnection(connection.username().orElseThrow(), connection.password().orElseThrow())
                    : factory.createConnection();
        }

        @Override
        public String toString() {
            return "Direct";
        }
    }

    record SuppliedDataSource(DataSource dataSource) implements Source {
        @Override
        public String toString() {
            return "SuppliedDataSource";
        }
    }

    record NamedDataSource(String name) implements Source {
    }

    record SuppliedFactory(ConnectionFactory factory) implements Source {
        @Override
        public String toString() {
            return "SuppliedFactory";
        }
    }

    record NamedFactory(String name) implements Source {
    }
}
