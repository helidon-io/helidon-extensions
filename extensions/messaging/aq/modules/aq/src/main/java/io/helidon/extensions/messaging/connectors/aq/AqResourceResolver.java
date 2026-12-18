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

import java.util.Objects;
import java.util.Properties;
import java.util.function.Supplier;

import javax.jms.ConnectionFactory;
import javax.jms.JMSException;
import javax.sql.DataSource;

import io.helidon.messaging.MessagingException;
import io.helidon.service.registry.ServiceRegistry;

import oracle.jms.AQjmsFactory;

/**
 * Resolves shared application resources without taking ownership of them.
 */
final class AqResourceResolver {
    private final Supplier<ServiceRegistry> registry;

    AqResourceResolver(ServiceRegistry registry) {
        Objects.requireNonNull(registry);
        this.registry = () -> registry;
    }

    AqResourceResolver(Supplier<ServiceRegistry> registry) {
        this.registry = Objects.requireNonNull(registry);
    }

    ConnectionFactory resolve(AqRuntimeConfig config) {
        try {
            return switch (config.source()) {
            case AqRuntimeConfig.SuppliedFactory(var factory) -> factory;
            case AqRuntimeConfig.NamedFactory(var name) -> named(config, ConnectionFactory.class, name);
            case AqRuntimeConfig.SuppliedDataSource(var source) -> AQjmsFactory.getConnectionFactory(source, true);
            case AqRuntimeConfig.NamedDataSource(var name) ->
                    AQjmsFactory.getConnectionFactory(named(config, DataSource.class, name), true);
            case AqRuntimeConfig.Direct(var connection) ->
                    AQjmsFactory.getConnectionFactory(connection.url(), new Properties(), true);
            };
        } catch (JMSException e) {
            throw new MessagingException("Cannot resolve AQ connection factory for channel " + config.channelName(), e);
        }
    }

    private <T> T named(AqRuntimeConfig config, Class<T> type, String name) {
        return registry.get().firstNamed(type, name)
                .orElseThrow(() -> new MessagingException("No " + type.getSimpleName() + " named " + name
                                                                  + " is registered for AQ channel " + config.channelName()));
    }
}
