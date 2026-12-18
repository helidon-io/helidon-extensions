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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import javax.jms.Connection;
import javax.jms.ConnectionFactory;
import javax.jms.Destination;
import javax.jms.JMSException;
import javax.jms.MessageConsumer;
import javax.jms.MessageProducer;
import javax.jms.Session;
import javax.jms.Topic;
import javax.naming.NamingException;

import io.helidon.messaging.MessagingException;

import oracle.jms.AQjmsSession;

/**
 * Owns one channel's provider resources, including resources returned after startup cancellation.
 */
final class AqResources implements AutoCloseable {
    private final AqRuntimeConfig config;
    private final AqResourceResolver resolver;
    private final ReentrantLock lock = new ReentrantLock();
    private final CompletableFuture<Long> ready = new CompletableFuture<>();
    private final CompletableFuture<Void> terminated = new CompletableFuture<>();

    private Connection connection;
    private Thread initializer;
    private Condition activation;
    private boolean permitted;
    private Throwable activationFailure;
    private boolean started;
    private boolean closed;
    private boolean initializationFinished;
    private boolean closingConnection;
    private Throwable closeFailure;
    private volatile Session session;
    private volatile MessageConsumer consumer;
    private volatile MessageProducer producer;

    AqResources(AqRuntimeConfig config, AqResourceResolver resolver) {
        this.config = Objects.requireNonNull(config);
        this.resolver = Objects.requireNonNull(resolver);
    }

    void open() {
        open(config.incoming() ? lock.newCondition() : null);
    }

    void openReplacement() {
        open(null);
    }

    Session session() {
        return Objects.requireNonNull(session, "AQ session is not ready");
    }

    MessageConsumer consumer() {
        return Objects.requireNonNull(consumer, "AQ consumer is not ready");
    }

    MessageProducer producer() {
        return Objects.requireNonNull(producer, "AQ producer is not ready");
    }

    boolean activate() throws InterruptedException {
        lock.lock();
        try {
            permitted = true;
            activation.signalAll();
            while (!initializationFinished && !closed) {
                try {
                    activation.await();
                } catch (InterruptedException e) {
                    if (activationFailure == null) {
                        // The activation waiter has left, even if cancellation has not reached the worker yet.
                        activationFailure = e;
                        throw e;
                    }
                    Thread.currentThread().interrupt();
                    throw startupFailure(activationFailure);
                }
            }
            if (activationFailure != null) {
                throw startupFailure(activationFailure);
            }
            return !closed;
        } finally {
            lock.unlock();
        }
    }

    void forceClose() {
        requestClose(true);
    }

    CompletionStage<Throwable> closeAsync() {
        requestClose(false);
        // Preserve the provider's throwable verbatim, including a CompletionException with no cause.
        return terminated.handle((_, failure) -> failure);
    }

    void awaitCleanup() {
        try {
            terminated.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MessagingException("Interrupted while retiring AQ channel " + config.channelName(), e);
        } catch (ExecutionException _) {
            // A broken connection can report a close failure after all cleanup has completed.
        }
    }

    @Override
    public void close() {
        long deadline = System.nanoTime() + TimeUnit.NANOSECONDS.convert(config.closeTimeout());
        forceClose();
        awaitClose(deadline);
    }

    void awaitClose(long deadline) {
        // Cleanup is bounded even when the caller was interrupted to cancel provider work.
        boolean interrupted = Thread.interrupted();
        try {
            terminated.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            throw new MessagingException("Interrupted while closing AQ channel " + config.channelName(), e);
        } catch (ExecutionException e) {
            throw new MessagingException("Cannot close AQ channel " + config.channelName(), e.getCause());
        } catch (TimeoutException e) {
            throw new MessagingException("Timed out closing AQ channel " + config.channelName(), e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void requestClose(boolean force) {
        Connection closing;
        Thread starting;
        lock.lock();
        try {
            if (closed && !force) {
                return;
            }
            closed = true;
            closing = connection;
            connection = null;
            if (closing != null) {
                closingConnection = true;
            }
            starting = initializationFinished ? null : initializer;
            if (!started) {
                initializationFinished = true;
            }
            ready.completeExceptionally(new MessagingException("AQ channel closed during startup"));
            if (activation != null) {
                activation.signalAll();
            }
            completeTermination();
        } finally {
            lock.unlock();
        }
        if (starting != null && starting != Thread.currentThread()) {
            starting.interrupt();
        }
        if (closing != null) {
            closeConnection(closing);
        }
    }

    private void open(Condition activation) {
        long deadline = System.nanoTime() + TimeUnit.NANOSECONDS.convert(config.reconnect().connectTimeout());
        lock.lock();
        try {
            if (closed || started) {
                throw new IllegalStateException("AQ channel cannot be started more than once or after closing");
            }
            started = true;
            this.activation = activation;
            initializer = Thread.ofVirtual()
                    .name("aq-start-" + config.channelName())
                    .unstarted(this::initialize);
            initializer.start();
        } finally {
            lock.unlock();
        }
        awaitReady(deadline);
    }

    private void initialize() {
        try {
            ConnectionFactory factory = resolver.resolve(config);
            if (isClosed()) {
                return;
            }
            Connection created = config.source().createConnection(factory);
            if (!publish(created)) {
                return;
            }
            if (config.clientId().isPresent()) {
                created.setClientID(config.clientId().orElseThrow());
            }
            Session createdSession = created.createSession(config.transacted(),
                                                          config.transacted()
                                                                  ? Session.SESSION_TRANSACTED
                                                                  : Session.CLIENT_ACKNOWLEDGE);
            session = createdSession;
            if (isClosed()) {
                closeLate(createdSession);
                return;
            }
            Destination destination = destination(createdSession);
            if (isClosed()) {
                closeLate(createdSession);
                return;
            }
            if (config.incoming()) {
                MessageConsumer createdConsumer = createConsumer(createdSession, destination);
                if (isClosed()) {
                    closeLate(createdConsumer, createdSession);
                    return;
                }
                consumer = createdConsumer;
                if (activation != null) {
                    ready.complete(System.nanoTime());
                    lock.lock();
                    try {
                        while (!closed && !permitted) {
                            activation.await();
                        }
                    } finally {
                        lock.unlock();
                    }
                }
                if (isClosed()) {
                    return;
                }
                created.start();
            } else {
                MessageProducer createdProducer = createdSession instanceof AQjmsSession aq
                        && config.destinationType() == AqDestinationType.TOPIC
                        ? aq.createPublisher((Topic) destination)
                        : createdSession.createProducer(destination);
                if (isClosed()) {
                    closeLate(createdProducer, createdSession);
                    return;
                }
                var transformation = config.send().enqueueTransformation();
                if (transformation.isPresent()) {
                    AqEnqueueTransformation.configure(createdProducer, transformation.orElseThrow());
                    AqEnqueueTransformation.requireClassicDestination(createdSession, destination);
                    if (isClosed()) {
                        closeLate(createdProducer, createdSession);
                        return;
                    }
                }
                producer = createdProducer;
            }
            if (activation == null) {
                ready.complete(System.nanoTime());
            }
        } catch (Throwable failure) {
            boolean activationCancelled;
            lock.lock();
            try {
                activationCancelled = activation != null && (closed || activationFailure != null);
                if (failure instanceof Error && (closed || activation != null)) {
                    // The source can leave its wait before cancellation reaches this generation.
                    recordCloseFailure(failure);
                }
                if (activation != null && !activationCancelled) {
                    activationFailure = failure;
                }
            } finally {
                lock.unlock();
            }
            ready.completeExceptionally(failure);
            forceClose();
            if (activationCancelled && failure instanceof Error error) {
                // Notify the worker's uncaught exception handler even if the provider never finishes closing.
                throw error;
            }
        } finally {
            lock.lock();
            try {
                initializationFinished = true;
                if (activation != null) {
                    activation.signalAll();
                }
                completeTermination();
            } finally {
                lock.unlock();
            }
        }
    }

    private boolean publish(Connection created) {
        boolean accepted;
        lock.lock();
        try {
            accepted = !closed;
            if (accepted) {
                connection = created;
            } else {
                closingConnection = true;
            }
        } finally {
            lock.unlock();
        }
        if (!accepted) {
            closeConnection(created);
        }
        return accepted;
    }

    private boolean isClosed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    private Destination destination(Session current) throws JMSException, NamingException {
        if (config.jndi().isPresent()) {
            return AqJndiDestination.resolve(config.jndi().orElseThrow(), config.destinationType());
        }
        if (config.schema().isPresent()) {
            AQjmsSession aq = aqSession(current);
            return switch (config.destinationType()) {
            case QUEUE -> aq.getQueue(config.schema().orElseThrow(), config.destination());
            case TOPIC -> aq.getTopic(config.schema().orElseThrow(), config.destination());
            };
        }
        return switch (config.destinationType()) {
        case QUEUE -> current.createQueue(config.destination());
        case TOPIC -> current.createTopic(config.destination());
        };
    }

    private MessageConsumer createConsumer(Session current, Destination destination) throws JMSException {
        var receive = config.receive();
        String selector = receive.messageSelector().orElse(null);
        if (receive.recipientName().isPresent()) {
            return aqSession(current).createTopicReceiver((Topic) destination,
                                                         receive.recipientName().orElseThrow(),
                                                         selector,
                                                         AqMessageMapper.payloadFactory(config));
        }
        if (receive.durable() && config.payloadType() != AqPayloadType.JMS) {
            return aqSession(current).createDurableSubscriber((Topic) destination,
                                                             receive.subscriptionName().orElseThrow(),
                                                             selector,
                                                             receive.noLocal(),
                                                             AqMessageMapper.payloadFactory(config));
        }
        if (config.payloadType() != AqPayloadType.JMS) {
            return aqSession(current).createConsumer(destination,
                                                     selector,
                                                     AqMessageMapper.payloadFactory(config),
                                                     null,
                                                     receive.noLocal());
        }
        if (receive.durable()) {
            return current.createDurableSubscriber((Topic) destination,
                                                   receive.subscriptionName().orElseThrow(),
                                                   selector,
                                                   receive.noLocal());
        }
        return current.createConsumer(destination, selector, receive.noLocal());
    }

    private AQjmsSession aqSession(Session current) {
        if (current instanceof AQjmsSession aq) {
            return aq;
        }
        throw new MessagingException("Oracle AQ session required for channel " + config.channelName());
    }

    private void awaitReady(long deadline) {
        try {
            AqReconnectSupport.awaitInitialization(ready, deadline);
        } catch (InterruptedException e) {
            forceClose();
            Thread.currentThread().interrupt();
            throw new MessagingException("Interrupted while starting AQ channel " + config.channelName(), e);
        } catch (TimeoutException e) {
            forceClose();
            throw new AqConnectionTimeoutException("Timed out connecting AQ channel " + config.channelName(), e);
        } catch (ExecutionException e) {
            throw startupFailure(e.getCause());
        }
    }

    private RuntimeException startupFailure(Throwable cause) {
        if (cause instanceof RuntimeException failure) {
            return failure;
        }
        if (cause instanceof Error failure) {
            throw failure;
        }
        return new MessagingException("Cannot start AQ channel " + config.channelName(), cause);
    }

    private void closeConnection(Connection closing) {
        Thread.ofVirtual().name("aq-close-" + config.channelName()).start(() -> {
            Throwable failure = null;
            try {
                // Closing the connection also closes its sessions, consumers and producers.
                closing.close();
            } catch (Throwable e) {
                failure = e;
            } finally {
                lock.lock();
                try {
                    closingConnection = false;
                    if (failure != null) {
                        recordCloseFailure(failure);
                    }
                    completeTermination();
                } finally {
                    lock.unlock();
                }
            }
        });
    }

    private void closeLate(AutoCloseable... lateResources) {
        for (AutoCloseable resource : lateResources) {
            try {
                resource.close();
            } catch (Throwable failure) {
                lock.lock();
                try {
                    recordCloseFailure(failure);
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    private void recordCloseFailure(Throwable failure) {
        if (closeFailure == null) {
            closeFailure = failure;
        } else if (closeFailure != failure) {
            closeFailure.addSuppressed(failure);
        }
    }

    private void completeTermination() {
        if (closed && initializationFinished && !closingConnection) {
            if (closeFailure == null) {
                terminated.complete(null);
            } else {
                terminated.completeExceptionally(closeFailure);
            }
        }
    }
}
