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
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import io.helidon.messaging.MessagingException;

/**
 * Serializes replacement of single-use resource generations. Failed operations are never replayed.
 */
final class AqResourceManager implements AutoCloseable {
    private static final System.Logger LOGGER = System.getLogger(AqResourceManager.class.getName());

    private final AqRuntimeConfig config;
    private final AqResourceResolver resolver;
    private final ReentrantLock lock;
    private final Condition changed;
    private final Set<Thread> recoveryWorkers = new LinkedHashSet<>();
    private final CompletableFuture<Void> recoveryStopped = new CompletableFuture<>();
    private final AtomicReference<Runnable> latestReport = new AtomicReference<>();

    // A replacement may take ownership only after the previous generation has finished cleanup.
    private AqResources generation;
    private State state = State.NEW;
    private long publishedAt;
    private Throwable failure;

    AqResourceManager(AqRuntimeConfig config, AqResourceResolver resolver) {
        this(config, resolver, new ReentrantLock());
    }

    AqResourceManager(AqRuntimeConfig config, AqResourceResolver resolver, ReentrantLock lock) {
        this.config = Objects.requireNonNull(config);
        this.resolver = Objects.requireNonNull(resolver);
        this.lock = lock;
        this.changed = lock.newCondition();
    }

    AqResources open() {
        AqResources resources;
        lock.lock();
        try {
            if (state != State.NEW) {
                throw new MessagingException("AQ channel cannot be started more than once or after closing");
            }
            resources = beginOpening();
        } finally {
            lock.unlock();
        }
        try {
            resources.open();
            if (!config.incoming() && !publish(resources)) {
                throw new MessagingException("AQ channel closed during startup");
            }
            return resources;
        } catch (Throwable e) {
            // A concurrent drain may already have cancelled the attempt. Only force re-signals the worker.
            resources.closeAsync();
            fail(resources, e);
            throw e;
        }
    }

    boolean activate(AqResources initial) throws InterruptedException {
        return initial.activate() && publish(initial);
    }

    AqResources awaitReady() {
        return awaitReady(null, 0);
    }

    AqResources awaitReady(Duration timeout) {
        return awaitReady(timeout, System.nanoTime());
    }

    AqResources awaitReady(Duration timeout, long startedAt) {
        long budget = timeout == null ? 0 : TimeUnit.NANOSECONDS.convert(timeout);
        lock.lock();
        try {
            long remaining = timeout == null ? 0 : budget - (System.nanoTime() - startedAt);
            while (true) {
                if (state == State.STOPPED) {
                    if (timeout == null) {
                        return null;
                    }
                    throw new MessagingException("AQ channel recovery has stopped");
                }
                if (state == State.READY) {
                    // A waiter can reacquire the lock after a late replacement has already been published.
                    if (timeout != null && publishedAt - startedAt > budget) {
                        throw new MessagingException("Timed out waiting for AQ connection recovery");
                    }
                    return generation;
                }
                if (state == State.NEW || state == State.FAILED) {
                    throw new MessagingException("AQ channel connection is unavailable", failure);
                }
                try {
                    if (timeout == null) {
                        changed.await();
                    } else {
                        if (remaining <= 0) {
                            throw new MessagingException("Timed out waiting for AQ connection recovery", failure);
                        }
                        remaining = changed.awaitNanos(remaining);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new MessagingException("Interrupted waiting for AQ connection recovery", e);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    boolean current(AqResources generation) {
        lock.lock();
        try {
            return state == State.READY && this.generation == generation;
        } finally {
            lock.unlock();
        }
    }

    boolean reconnect(AqResources failed, Throwable cause) {
        return canRecover(cause) && startRecovery(failed, cause);
    }

    boolean canRecover(Throwable cause) {
        return config.reconnect().enabled() && AqReconnectSupport.recoverable(cause);
    }

    boolean startRecovery(AqResources failed, Throwable cause) {
        lock.lock();
        try {
            if (state == State.STOPPED || state == State.NEW || state == State.FAILED) {
                return false;
            }
            if (generation != failed || state == State.RETIRING) {
                return true;
            }
            failure = cause;
            state = State.RETIRING;
            failed.forceClose();
            var attempt = new Recovery(failed);
            Thread recovery = Thread.ofVirtual().name("aq-reconnect-" + config.channelName()).unstarted(attempt::run);
            recoveryWorkers.add(recovery);
            recovery.start();
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    void stopRecovery() {
        AqResources pending = stopAttempts();
        if (pending != null) {
            pending.forceClose();
        }
    }

    AqResources stopAttempts() {
        lock.lock();
        try {
            AqResources opening = state == State.OPENING ? generation : null;
            stop(false);
            return opening;
        } finally {
            lock.unlock();
        }
    }

    void forceClose() {
        AqResources closing = shutdown(true);
        if (closing != null) {
            closing.forceClose();
        }
    }

    CompletionStage<Throwable> closeAsync() {
        AqResources closing = shutdown(false);
        return closing == null ? recoveryStopped.thenApply(_ -> null)
                : closing.closeAsync().thenCombine(recoveryStopped, (failure, _) -> failure);
    }

    @Override
    public void close() {
        closeUntil(System.nanoTime() + TimeUnit.NANOSECONDS.convert(config.closeTimeout()));
    }

    void closeUntil(long deadline) {
        AqResources closing = shutdown(false);
        if (closing != null) {
            closing.forceClose();
            closing.awaitClose(deadline);
        }
    }

    AqResources shutdown(boolean force) {
        lock.lock();
        try {
            stop(force);
            return generation;
        } finally {
            lock.unlock();
        }
    }

    private static void startReporter(String channel, AtomicReference<Runnable> latest, Runnable event) {
        Thread.ofVirtual().name("aq-reconnect-report-" + channel).inheritInheritableThreadLocals(false).start(() -> {
            try {
                event.run();
            } catch (RuntimeException _) {
                // A failed logger must not alter recovery or prevent the next diagnostic.
            } finally {
                // Release the slot even on Error, or hand the newest pending event to a fresh worker.
                if (!latest.compareAndSet(event, null)) {
                    startReporter(channel, latest, latest.get());
                }
            }
        });
    }

    private void report(Runnable event) {
        // Keep only the latest pending event if the channel's logging provider stalls.
        if (latestReport.getAndSet(event) == null) {
            startReporter(config.channelName(), latestReport, event);
        }
    }

    private void stop(boolean force) {
        if (state != State.STOPPED || force) {
            state = State.STOPPED;
            recoveryWorkers.forEach(Thread::interrupt);
            changed.signalAll();
            if (recoveryWorkers.isEmpty()) {
                recoveryStopped.complete(null);
            }
        }
    }

    private AqResources beginOpening() {
        generation = new AqResources(config, resolver);
        state = State.OPENING;
        return generation;
    }

    private boolean publish(AqResources resources) {
        lock.lock();
        try {
            if (state != State.OPENING || generation != resources) {
                return false;
            }
            publishedAt = System.nanoTime();
            state = State.READY;
            if (failure != null) {
                // Queue recovery success before another disconnect can supersede this generation.
                String channel = config.channelName();
                report(() -> LOGGER.log(System.Logger.Level.INFO, "AQ channel {0} reconnected", channel));
            }
            failure = null;
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void fail(AqResources resources, Throwable cause) {
        lock.lock();
        try {
            if (generation == resources && (state == State.OPENING || state == State.RETIRING)) {
                state = State.FAILED;
                failure = cause;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    private enum State {
        NEW, OPENING, READY, RETIRING, FAILED, STOPPED
    }

    // Retry owns scheduling. Each invocation may replace only the generation retired by this recovery.
    private final class Recovery implements Supplier<Boolean> {
        private AqResources retiring;

        private Recovery(AqResources retiring) {
            this.retiring = retiring;
        }

        @Override
        public Boolean get() {
            AqResources replacement = nextAttempt();
            if (replacement == null) {
                return false;
            }
            try {
                replacement.openReplacement();
            } catch (Throwable e) {
                retiring = replacement;
                boolean recoverable;
                try {
                    replacement.forceClose();
                    recoverable = AqReconnectSupport.recoverable(e);
                } catch (RuntimeException inspectionFailure) {
                    fail(replacement, inspectionFailure);
                    return false;
                }
                lock.lock();
                try {
                    if (state != State.OPENING || generation != replacement) {
                        return false;
                    }
                    failure = e;
                    state = recoverable ? State.RETIRING : State.FAILED;
                    changed.signalAll();
                } finally {
                    lock.unlock();
                }
                if (!recoverable) {
                    return false;
                }
                throw new MessagingException("AQ connection recovery attempt failed", e);
            }
            if (publish(replacement)) {
                return true;
            }
            replacement.forceClose();
            return false;
        }

        private AqResources nextAttempt() {
            // A provider can ignore cancellation. Never overlap it with a new connection attempt.
            AqResources previous = retiring;
            try {
                previous.awaitCleanup();
            } catch (MessagingException e) {
                fail(previous, e);
                return null;
            }
            lock.lock();
            try {
                if (state != State.RETIRING || generation != previous) {
                    return null;
                }
                return beginOpening();
            } finally {
                lock.unlock();
            }
        }

        private void run() {
            Throwable terminalFailure = null;
            String channel = config.channelName();
            try {
                report(() -> LOGGER.log(System.Logger.Level.WARNING,
                                        "AQ channel {0} lost its provider connection; reconnecting", channel));
                config.reconnect().retry().invoke(this);
            } catch (RuntimeException e) {
                fail(retiring, e);
            } finally {
                lock.lock();
                try {
                    if (state == State.FAILED && generation == retiring) {
                        terminalFailure = failure;
                    }
                    recoveryWorkers.remove(Thread.currentThread());
                    if (state == State.STOPPED && recoveryWorkers.isEmpty()) {
                        recoveryStopped.complete(null);
                    }
                } finally {
                    lock.unlock();
                }
            }
            // Logging is outside both the retry decision and shutdown's worker barrier.
            if (terminalFailure != null) {
                Throwable cause = terminalFailure;
                report(() -> LOGGER.log(System.Logger.Level.ERROR,
                                        "AQ channel " + channel + " connection recovery stopped", cause));
            }
        }
    }
}
