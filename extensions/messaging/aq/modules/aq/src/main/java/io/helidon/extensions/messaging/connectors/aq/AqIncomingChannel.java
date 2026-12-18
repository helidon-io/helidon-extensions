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

import javax.jms.JMSException;
import javax.jms.Message;

import io.helidon.messaging.ConnectorDelivery;
import io.helidon.messaging.ConnectorDeliveryReservation;
import io.helidon.messaging.IncomingConnectorContext;
import io.helidon.messaging.MessageBatch;
import io.helidon.messaging.MessagingException;
import io.helidon.messaging.spi.IncomingChannel;

/**
 * Serial receive/process/settle loop on the Messaging-owned source thread.
 */
final class AqIncomingChannel implements IncomingChannel {
    private static final System.Logger LOGGER = System.getLogger(AqIncomingChannel.class.getName());

    private final AqRuntimeConfig config;
    private final AqIncomingLifecycle lifecycle;

    AqIncomingChannel(AqRuntimeConfig config, AqResourceResolver resolver) {
        this.config = Objects.requireNonNull(config);
        this.lifecycle = new AqIncomingLifecycle(config, resolver);
    }

    @Override
    public void run(IncomingConnectorContext context) {
        Objects.requireNonNull(context);
        if (!lifecycle.start()) {
            return;
        }
        Throwable failure = null;
        try {
            if (context.maxDeliveryMessages() < 1) {
                throw new MessagingException("AQ incoming channel requires capacity for one message");
            }
            AqResources initial = lifecycle.prepare();
            if (initial == null || !context.awaitRunning() || !lifecycle.activate(initial)) {
                return;
            }
            receiveLoop(context);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (!lifecycle.forced()) {
                var interrupted = new MessagingException("Interrupted AQ incoming channel " + config.channelName(), e);
                failure = interrupted;
                throw interrupted;
            }
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                lifecycle.finish();
            } catch (RuntimeException | Error closeFailure) {
                if (failure == null) {
                    throw closeFailure;
                }
                if (failure != closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
    }

    @Override
    public void drain() {
        lifecycle.drain();
    }

    @Override
    public void forceClose() {
        lifecycle.forceClose();
    }

    @Override
    public void close() {
        lifecycle.close();
    }

    private void receiveLoop(IncomingConnectorContext context) throws InterruptedException {
        try {
            AqResources current;
            while ((current = lifecycle.ready()) != null) {
                var available = context.tryReserveDelivery();
                if (available.isEmpty()) {
                    lifecycle.awaitCapacity();
                    continue;
                }
                try (var reservation = available.orElseThrow()) {
                    if (lifecycle.beginReceive()) {
                        receive(current, reservation);
                    }
                }
            }
        } catch (JMSException e) {
            if (!lifecycle.forced()) {
                throw new MessagingException("AQ receive or settlement failed on " + config.channelName(), e);
            }
        } catch (RuntimeException e) {
            if (!lifecycle.forced()) {
                throw e;
            }
        }
    }

    private void receive(AqResources current, ConnectorDeliveryReservation reservation) throws JMSException {
        Message nativeMessage = null;
        try {
            try {
                nativeMessage = current.consumer().receive(config.receive().receiveTimeout().toMillis());
            } finally {
                lifecycle.endReceive(nativeMessage != null);
            }
        } catch (JMSException | RuntimeException e) {
            if (lifecycle.stopping() || lifecycle.recover(current, e)) {
                return;
            }
            throw e;
        }
        if (nativeMessage == null || lifecycle.forced()) {
            return;
        }
        ConnectorDelivery delivery = null;
        boolean abandonRequired = true;
        Throwable failure = null;
        try {
            AqMessage<?> message;
            RuntimeException mappingFailure = null;
            try {
                message = AqMessageMapper.fromNative(nativeMessage, config);
            } catch (RuntimeException e) {
                if (e instanceof AqMappingException && lifecycle.recover(current, e)) {
                    abandonRequired = false;
                    return;
                }
                mappingFailure = new MessagingException("Cannot map incoming AQ message", e);
                message = AqMessageMapper.metadataOnly(nativeMessage);
            }
            MessageBatch<?> batch = MessageBatch.create(message);
            if (lifecycle.forced()) {
                return;
            }
            delivery = mappingFailure == null
                    ? reservation.start(batch)
                    : reservation.startFailed(batch, mappingFailure);
            lifecycle.published(delivery);
            delivery.await();
            if (!lifecycle.beginSettlement()) {
                return;
            }
            try {
                if (config.transacted()) {
                    current.session().commit();
                } else {
                    nativeMessage.acknowledge();
                }
            } catch (JMSException | RuntimeException e) {
                if (!lifecycle.recover(current, e)) {
                    if (lifecycle.forced()) {
                        LOGGER.log(System.Logger.Level.WARNING,
                                   "AQ settlement outcome is unknown after forced shutdown on " + config.channelName(), e);
                    }
                    throw e;
                }
                // Oracle decides whether an uncertain settlement is redelivered on the replacement.
            }
            abandonRequired = false;
        } catch (JMSException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                if (abandonRequired && lifecycle.beginSettlement()) {
                    abandon(current, failure);
                }
            } finally {
                lifecycle.released();
                if (delivery != null) {
                    delivery.close();
                }
            }
        }
    }

    private void abandon(AqResources current, Throwable failure) throws JMSException {
        try {
            if (config.transacted()) {
                current.session().rollback();
            } else {
                current.session().recover();
            }
        } catch (JMSException | RuntimeException e) {
            if (failure == null) {
                throw e;
            }
            if (failure != e) {
                failure.addSuppressed(e);
            }
        }
    }
}
