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

import java.sql.SQLRecoverableException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;

import javax.jms.Connection;
import javax.jms.ConnectionFactory;
import javax.jms.JMSException;
import javax.jms.MessageConsumer;
import javax.jms.Queue;
import javax.jms.Session;
import javax.jms.TextMessage;

import io.helidon.messaging.ConnectorDelivery;
import io.helidon.messaging.ConnectorDeliveryReservation;
import io.helidon.messaging.IncomingConnectorContext;
import io.helidon.messaging.MessageBatch;
import io.helidon.messaging.MessagingChannel;
import io.helidon.messaging.MessagingException;
import io.helidon.messaging.MessagingGraph;
import io.helidon.service.registry.ServiceRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(10)
class AqDrainTest {
    @Test
    void testIdleGraphClosesBeforeLongReceiveTimeout() throws Exception {
        Client client = client();
        CountDownLatch receiving = new CountDownLatch(1);
        CountDownLatch consumerClosed = new CountDownLatch(1);
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            receiving.countDown();
            try {
                consumerClosed.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        AtomicInteger deliveries = new AtomicInteger();
        var incoming = AqConnector.builder()
                .name("aq")
                .connectionFactory(client.factory())
                .destination("ORDERS")
                .receiveTimeout(Duration.ofSeconds(30))
                .closeTimeout(Duration.ofSeconds(2))
                .build()
                .incoming(channelConfig());
        var channel = MessagingChannel.create("orders", String.class);
        var graph = MessagingGraph.builder()
                .shutdownTimeout(Duration.ofMillis(500))
                .channel(channel)
                .incomingChannel(channel, incoming)
                .payloadSink(channel, _ -> deliveries.incrementAndGet())
                .build();
        try {
            graph.start();
            assertThat(receiving.await(2, TimeUnit.SECONDS), is(true));
            graph.close();
        } finally {
            consumerClosed.countDown();
            incoming.forceClose();
            incoming.close();
        }

        assertThat(deliveries.get(), is(0));
        verify(client.consumer()).receive(30_000);
        verify(client.consumer(), never()).close();
        verify(client.connection()).close();
        verify(client.session(), never()).commit();
    }

    @Test
    void testMessageReturnedDuringDrainClearsAcquisitionInterruptBeforeSettlement() throws Exception {
        Client client = client();
        CountDownLatch receiving = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch releaseReceive = new CountDownLatch(1);
        TextMessage message = message();
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            receiving.countDown();
            awaitIgnoringInterruption(releaseReceive, interrupted);
            return message;
        });
        doAnswer(_ -> {
            assertThat(Thread.currentThread().isInterrupted(), is(false));
            return null;
        }).when(client.session()).commit();
        ConnectorDeliveryReservation reservation = reservation();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(receiving.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(interrupted.await(2, TimeUnit.SECONDS), is(true));
            verify(reservation, never()).start(any(MessageBatch.class));
            verify(reservation, never()).close();
            verify(client.session(), never()).commit();
            verify(client.connection(), never()).close();
            releaseReceive.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            releaseReceive.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        assertThat(runner.isAlive(), is(false));
        var order = inOrder(reservation, client.session(), client.connection());
        order.verify(reservation).start(any(MessageBatch.class));
        order.verify(client.session()).commit();
        order.verify(reservation).close();
        order.verify(client.connection()).close();
        verify(reservation).start(any(MessageBatch.class));
        verify(client.session()).commit();
        verify(reservation).close();
        verify(client.session(), never()).rollback();
        verify(client.consumer(), never()).close();
        verify(client.consumer()).receive(30_000);
    }

    @Test
    void testReceiveCancelledDuringDrainCompletesNormally() throws Exception {
        Client client = client();
        CountDownLatch receiving = new CountDownLatch(1);
        CountDownLatch consumerClosed = new CountDownLatch(1);
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            receiving.countDown();
            try {
                consumerClosed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                JMSException failure = new JMSException("receive cancelled");
                failure.setLinkedException(e);
                throw failure;
            }
            return null;
        });
        ConnectorDeliveryReservation reservation = reservation();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(receiving.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            consumerClosed.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        assertThat(runner.isAlive(), is(false));
        verify(reservation, never()).start(any(MessageBatch.class));
        verify(client.consumer(), never()).close();
        verify(client.connection()).close();
    }

    @Test
    void testDrainPreservesPreexistingReceiveInterrupt() throws Exception {
        Client client = client();
        CountDownLatch receiving = new CountDownLatch(1);
        CountDownLatch releaseReceive = new CountDownLatch(1);
        TextMessage message = message();
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            Thread.currentThread().interrupt();
            receiving.countDown();
            // Keep the external interrupt visible while drain inspects the source thread.
            while (releaseReceive.getCount() != 0) {
                Thread.onSpinWait();
            }
            return message;
        });
        doAnswer(_ -> {
            assertThat(Thread.currentThread().isInterrupted(), is(true));
            return null;
        }).when(client.session()).commit();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(receiving.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            releaseReceive.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            releaseReceive.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        assertThat(runner.isAlive(), is(false));
        verify(client.session()).commit();
        verify(client.connection()).close();
    }

    @Test
    void testDrainDuringDeliveryPreservesSessionUntilCommit() throws Exception {
        Client client = client();
        TextMessage message = message();
        AtomicReference<Thread> receiveOwner = new AtomicReference<>();
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            receiveOwner.set(Thread.currentThread());
            return message;
        });
        doAnswer(_ -> {
            assertThat(Thread.currentThread(), sameInstance(receiveOwner.get()));
            return null;
        }).when(client.session()).commit();
        CountDownLatch delivering = new CountDownLatch(1);
        CountDownLatch releaseDelivery = new CountDownLatch(1);
        ConnectorDelivery delivery = mock(ConnectorDelivery.class);
        doAnswer(_ -> {
            delivering.countDown();
            releaseDelivery.await();
            return null;
        }).when(delivery).await();
        ConnectorDeliveryReservation reservation = mock(ConnectorDeliveryReservation.class);
        when(reservation.start(any(MessageBatch.class))).thenReturn(delivery);
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(delivering.await(2, TimeUnit.SECONDS), is(true));
            verify(client.consumer()).receive(30_000);
            channel.drain();
            assertThat(run.isDone(), is(false));
            verify(delivery, never()).close();
            verify(reservation, never()).close();
            verify(client.consumer(), never()).close();
            verify(client.connection(), never()).close();
            verify(client.session(), never()).commit();
            releaseDelivery.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            releaseDelivery.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        assertThat(runner.isAlive(), is(false));
        var order = inOrder(client.session(), delivery, reservation, client.connection());
        order.verify(client.session()).commit();
        order.verify(delivery).close();
        order.verify(reservation).close();
        order.verify(client.connection()).close();
        verify(client.consumer(), never()).close();
        verify(client.consumer()).receive(30_000);
    }

    @Test
    void testDrainDuringStartupClosesLateConsumerWithoutReceiving() throws Exception {
        Client client = client();
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.session().createConsumer(any(Queue.class), isNull(), eq(false))).thenAnswer(_ -> {
            creating.countDown();
            release.await();
            return client.consumer();
        });
        ConnectorDeliveryReservation reservation = reservation();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(creating.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            release.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        assertThat(runner.isAlive(), is(false));
        verify(client.consumer(), never()).receive(30_000);
        verify(client.connection(), never()).start();
        verify(client.connection()).close();
        verify(reservation, never()).start(any(MessageBatch.class));
    }

    @Test
    void testForceCloseInterruptsFactoryAgainAfterDrain() throws Exception {
        Client client = client();
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch drained = new CountDownLatch(1);
        CountDownLatch drainComplete = new CountDownLatch(1);
        CountDownLatch waitingAgain = new CountDownLatch(1);
        CountDownLatch interruptedAgain = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.factory().createConnection()).thenAnswer(_ -> {
            creating.countDown();
            awaitIgnoringInterruption(drainComplete, drained);
            // Consume any pending drain interrupts before allowing force to run.
            Thread.interrupted();
            waitingAgain.countDown();
            try {
                release.await();
                return client.connection();
            } catch (InterruptedException _) {
                interruptedAgain.countDown();
                throw new JMSException("factory cancelled");
            }
        });
        AqIncomingChannel channel = incoming(client, AqReconnectConfig.create(), Duration.ofSeconds(30));
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(creating.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(drained.await(2, TimeUnit.SECONDS), is(true));
            awaitCleanupWait(runner);
            drainComplete.countDown();
            assertThat(waitingAgain.await(2, TimeUnit.SECONDS), is(true));
            channel.forceClose();
            assertThat(interruptedAgain.await(1, TimeUnit.SECONDS), is(true));
            run.get(2, TimeUnit.SECONDS);
        } finally {
            drainComplete.countDown();
            release.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }
        verify(client.factory()).createConnection();
        verify(client.connection(), never()).start();
        verify(client.consumer(), never()).receive(30_000);
    }

    @Test
    void testDrainBeforeGraphActivationClosesPreparedConnection() throws Exception {
        Client client = client();
        AqIncomingChannel channel = incoming(client);
        IncomingConnectorContext context = mock(IncomingConnectorContext.class);
        CountDownLatch prepared = new CountDownLatch(1);
        CountDownLatch releaseGraph = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        when(context.maxDeliveryMessages()).thenReturn(1);
        when(context.awaitRunning()).thenAnswer(_ -> {
            prepared.countDown();
            releaseGraph.await();
            return true;
        });
        doAnswer(_ -> {
            closed.countDown();
            return null;
        }).when(client.connection()).close();

        FutureTask<Void> run = new FutureTask<>(() -> {
            channel.run(context);
            return null;
        });
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat("consumer prepared before graph activation", prepared.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat("drain closes the prepared connection", closed.await(2, TimeUnit.SECONDS), is(true));
            releaseGraph.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            releaseGraph.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }

        var order = inOrder(client.session(), context, client.connection());
        order.verify(client.session()).createConsumer(any(Queue.class), isNull(), eq(false));
        order.verify(context).awaitRunning();
        order.verify(client.connection()).close();
        verify(client.connection(), never()).start();
        verify(context, never()).tryReserveDelivery();
        verify(client.consumer(), never()).receive(30_000);
    }

    @Test
    void testDrainDuringInitialConnectionStartUnblocksProviderWithoutReceiving() throws Exception {
        Client client = client();
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        CountDownLatch connectionClosed = new CountDownLatch(1);
        CountDownLatch startCancelled = new CountDownLatch(1);
        doAnswer(_ -> {
            starting.countDown();
            try {
                releaseStart.await();
            } catch (InterruptedException _) {
                connectionClosed.await();
                startCancelled.countDown();
            }
            throw new JMSException("connection start cancelled");
        }).when(client.connection()).start();
        doAnswer(_ -> {
            connectionClosed.countDown();
            return null;
        }).when(client.connection()).close();
        ConnectorDeliveryReservation reservation = reservation();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(starting.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(startCancelled.await(2, TimeUnit.SECONDS), is(true));
            run.get(2, TimeUnit.SECONDS);
        } finally {
            releaseStart.countDown();
            connectionClosed.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }
        verify(client.factory()).createConnection();
        verify(client.connection()).close();
        verify(client.consumer(), never()).receive(30_000);
        verify(reservation, never()).start(any(MessageBatch.class));
    }

    @Test
    void testFatalStartErrorAfterDrainIsReportedByRunOrClose() throws Exception {
        Client client = client();
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        LinkageError failure = new LinkageError("provider failed during start");
        doAnswer(_ -> {
            starting.countDown();
            awaitIgnoringInterruption(releaseStart, interrupted);
            throw failure;
        }).when(client.connection()).start();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation());
        FutureTask<Void> close = new FutureTask<>(channel::close, null);
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(starting.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(interrupted.await(2, TimeUnit.SECONDS), is(true));
            releaseStart.countDown();
            assertThat(runner.join(Duration.ofSeconds(2)), is(true));
        } finally {
            releaseStart.countDown();
            if (runner.isAlive()) {
                channel.forceClose();
                runner.join(Duration.ofSeconds(2));
            }
            close.run();
        }

        boolean reported = false;
        for (var outcome : List.of(run, close)) {
            try {
                outcome.get(2, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                Throwable thrown = e.getCause();
                assertThat(thrown instanceof MessagingException ? thrown.getCause() : thrown, sameInstance(failure));
                reported = true;
            }
        }
        assertThat("run or close reports the provider error", reported, is(true));
        verify(client.connection()).close();
        verify(client.consumer(), never()).receive(30_000);
    }

    @Test
    void testFatalStartErrorAfterForceIsVisibleBeforeConnectionCloses() throws Exception {
        Client client = client();
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);
        var reported = new CompletableFuture<Throwable>();
        LinkageError failure = new LinkageError("provider failed after force");
        doAnswer(_ -> {
            Thread.currentThread().setUncaughtExceptionHandler((_, error) -> reported.complete(error));
            starting.countDown();
            awaitIgnoringInterruption(releaseStart, interrupted);
            throw failure;
        }).when(client.connection()).start();
        doAnswer(_ -> {
            closing.countDown();
            releaseClose.await();
            return null;
        }).when(client.connection()).close();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(starting.await(2, TimeUnit.SECONDS), is(true));
            channel.forceClose();
            assertThat(interrupted.await(2, TimeUnit.SECONDS), is(true));
            assertThat(closing.await(2, TimeUnit.SECONDS), is(true));
            run.get(2, TimeUnit.SECONDS);
            releaseStart.countDown();
            assertThat(reported.get(2, TimeUnit.SECONDS), sameInstance(failure));
        } finally {
            releaseStart.countDown();
            releaseClose.countDown();
            runner.join(Duration.ofSeconds(2));
        }
        assertThat(assertThrows(LinkageError.class, channel::close), sameInstance(failure));
    }

    @Test
    void testExternalCloseWaitsForActivationCleanupAfterForce() throws Exception {
        Client client = client();
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch startCancelled = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);
        doAnswer(_ -> {
            starting.countDown();
            try {
                releaseClose.await();
            } catch (InterruptedException _) {
                startCancelled.countDown();
                throw new JMSException("connection start cancelled");
            }
            return null;
        }).when(client.connection()).start();
        doAnswer(_ -> {
            closing.countDown();
            releaseClose.await();
            return null;
        }).when(client.connection()).close();
        AqIncomingChannel channel = incoming(client, AqReconnectConfig.create(), Duration.ofSeconds(30));
        FutureTask<Void> run = run(channel, reservation());
        FutureTask<Void> close = new FutureTask<>(channel::close, null);
        Thread runner = Thread.ofVirtual().start(run);
        Thread closer = null;
        try {
            assertThat(starting.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(startCancelled.await(2, TimeUnit.SECONDS), is(true));
            assertThat(closing.await(2, TimeUnit.SECONDS), is(true));
            awaitCleanupWait(runner);

            channel.forceClose();
            run.get(2, TimeUnit.SECONDS);
            closer = Thread.ofVirtual().start(close);
            awaitCleanupWait(closer);
            releaseClose.countDown();
            close.get(2, TimeUnit.SECONDS);
        } finally {
            releaseClose.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            if (closer != null) {
                closer.join(Duration.ofSeconds(2));
            }
            channel.close();
        }
        verify(client.connection()).close();
        verify(client.consumer(), never()).receive(30_000);
    }

    @Test
    void testProviderCloseExceptionWithoutCauseIsPreserved() throws Exception {
        Client client = client();
        var failure = new CompletionException("close failed", null);
        doThrow(failure).when(client.connection()).close();
        AqIncomingChannel channel = incoming(client);
        IncomingConnectorContext context = mock(IncomingConnectorContext.class);
        when(context.maxDeliveryMessages()).thenReturn(1);
        when(context.awaitRunning()).thenReturn(false);

        var result = assertThrows(MessagingException.class, () -> channel.run(context));
        assertThat(result.getCause(), sameInstance(failure));
        assertThat(assertThrows(MessagingException.class, channel::close).getCause(), sameInstance(failure));
    }

    @Test
    void testConnectionCloseFailureIsReportedAfterCancelledReceive() throws Exception {
        Client client = client();
        CountDownLatch receiving = new CountDownLatch(1);
        CountDownLatch closing = new CountDownLatch(1);
        when(client.consumer().receive(30_000)).thenAnswer(_ -> {
            receiving.countDown();
            try {
                closing.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        JMSException closeFailure = new JMSException("connection close failed");
        doAnswer(_ -> {
            closing.countDown();
            throw closeFailure;
        }).when(client.connection()).close();
        AqIncomingChannel channel = incoming(client);
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(receiving.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            ExecutionException result = assertThrows(ExecutionException.class, () -> run.get(2, TimeUnit.SECONDS));
            assertThat(result.getCause().getMessage(), containsString("Cannot close AQ channel"));
            assertThat(result.getCause().getCause(), sameInstance(closeFailure));
        } finally {
            closing.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            MessagingException result = assertThrows(MessagingException.class, channel::close);
            assertThat(result.getCause(), sameInstance(closeFailure));
        }

        assertThat(runner.isAlive(), is(false));
        verify(client.consumer(), never()).close();
        verify(client.connection()).close();
        verify(client.session(), never()).commit();
    }

    @Test
    void drainWhileReplacementStartsClosesItWithoutReceiving() throws Exception {
        Client original = client();
        Client replacement = client();
        loseConnection(original);
        when(original.factory().createConnection()).thenReturn(original.connection(), replacement.connection());
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(_ -> {
            starting.countDown();
            awaitIgnoringInterruption(release, interrupted);
            return null;
        }).when(replacement.connection()).start();
        AqIncomingChannel channel = incoming(original);
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(starting.await(2, TimeUnit.SECONDS), is(true));
            channel.drain();
            assertThat(interrupted.await(2, TimeUnit.SECONDS), is(true));
            release.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }
        verify(original.factory(), times(2)).createConnection();
        verify(replacement.connection()).close();
        verify(replacement.consumer(), never()).receive(30_000);
    }

    @Test
    void timedOutReplacementStartFinishesBeforeNextConnectionOpens() throws Exception {
        Client original = client();
        Client slow = client();
        Client healthy = client();
        loseConnection(original);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch startReturned = new CountDownLatch(1);
        doAnswer(_ -> {
            awaitIgnoringInterruption(release, interrupted);
            startReturned.countDown();
            return null;
        }).when(slow.connection()).start();
        when(original.factory().createConnection()).thenReturn(original.connection(), slow.connection()).thenAnswer(_ -> {
            assertThat(startReturned.getCount(), is(0L));
            return healthy.connection();
        });
        AqIncomingChannel channel = incoming(original, AqReconnectConfig.builder()
                .connectTimeout(Duration.ofMillis(500))
                .retry(retry -> retry.calls(2).delay(Duration.ZERO).overallTimeout(Duration.ofSeconds(5)))
                .build());
        when(healthy.consumer().receive(30_000)).thenAnswer(_ -> {
            channel.drain();
            return null;
        });
        FutureTask<Void> run = run(channel, reservation());
        Thread runner = Thread.ofVirtual().start(run);
        try {
            assertThat(interrupted.await(3, TimeUnit.SECONDS), is(true));
            release.countDown();
            run.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            channel.forceClose();
            runner.join(Duration.ofSeconds(2));
            channel.close();
        }
        verify(original.factory(), times(3)).createConnection();
        verify(slow.connection()).close();
        verify(slow.consumer(), never()).receive(30_000);
        verify(healthy.consumer()).receive(30_000);
    }

    private static void awaitCleanupWait(Thread thread) throws InterruptedException {
        // Preparation waits on a future and activation uses an untimed condition. Only cleanup uses a timed condition.
        while (thread.isAlive() && (thread.getState() != Thread.State.TIMED_WAITING
                || !(LockSupport.getBlocker(thread) instanceof Condition))) {
            TimeUnit.MILLISECONDS.sleep(1);
        }
        assertThat("cleanup must still be pending", thread.isAlive(), is(true));
    }

    private static void loseConnection(Client client) throws JMSException {
        JMSException failure = new JMSException("connection lost");
        failure.setLinkedException(new SQLRecoverableException("connection lost", "08006"));
        when(client.consumer().receive(30_000)).thenThrow(failure);
    }

    private static Client client() throws Exception {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        Session session = mock(Session.class);
        MessageConsumer consumer = mock(MessageConsumer.class);
        Queue queue = mock(Queue.class);
        when(factory.createConnection()).thenReturn(connection);
        when(connection.createSession(true, Session.SESSION_TRANSACTED)).thenReturn(session);
        when(session.createQueue("ORDERS")).thenReturn(queue);
        when(session.createConsumer(queue, null, false)).thenReturn(consumer);
        return new Client(factory, connection, session, consumer);
    }

    private static TextMessage message() throws Exception {
        TextMessage message = mock(TextMessage.class);
        when(message.getText()).thenReturn("payload");
        when(message.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        return message;
    }

    private static ConnectorDeliveryReservation reservation() {
        ConnectorDeliveryReservation reservation = mock(ConnectorDeliveryReservation.class);
        when(reservation.start(any(MessageBatch.class))).thenReturn(mock(ConnectorDelivery.class));
        return reservation;
    }

    private static FutureTask<Void> run(AqIncomingChannel channel, ConnectorDeliveryReservation reservation) {
        IncomingConnectorContext context = mock(IncomingConnectorContext.class);
        when(context.awaitRunning()).thenReturn(true);
        when(context.maxDeliveryMessages()).thenReturn(1);
        when(context.tryReserveDelivery()).thenReturn(Optional.of(reservation));
        return new FutureTask<>(() -> {
            channel.run(context);
            return null;
        });
    }

    private static AqIncomingChannel incoming(Client client) {
        return incoming(client, AqReconnectConfig.create());
    }

    private static AqIncomingChannel incoming(Client client, AqReconnectConfig reconnect) {
        return incoming(client, reconnect, Duration.ofSeconds(2));
    }

    private static AqIncomingChannel incoming(Client client, AqReconnectConfig reconnect, Duration closeTimeout) {
        AqRuntimeConfig config = AqRuntimeConfig.incoming(AqConnectorConfig.builder()
                .name("aq")
                .connectionFactory(client.factory())
                .reconnect(reconnect)
                .destination("ORDERS")
                .receiveTimeout(Duration.ofSeconds(30))
                .closeTimeout(closeTimeout)
                .buildPrototype(), channelConfig());
        return new AqIncomingChannel(config, new AqResourceResolver(mock(ServiceRegistry.class)));
    }

    private static AqIncomingConfig channelConfig() {
        return AqIncomingConfig.builder().connector("aq").channelName("orders").build();
    }

    private static void awaitIgnoringInterruption(CountDownLatch latch, CountDownLatch interruptedSignal) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    latch.await();
                    return;
                } catch (InterruptedException _) {
                    interrupted = true;
                    interruptedSignal.countDown();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Client(ConnectionFactory factory, Connection connection, Session session, MessageConsumer consumer) {
    }
}
