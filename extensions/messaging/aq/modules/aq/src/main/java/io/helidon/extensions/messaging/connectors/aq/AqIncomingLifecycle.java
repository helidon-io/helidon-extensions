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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import io.helidon.messaging.ConnectorDelivery;
import io.helidon.messaging.MessagingException;

/**
 * Coordinates one incoming source. Only the source advances the delivery phase.
 * Shutdown requests can escalate while an operation or its cleanup is still in progress.
 */
final class AqIncomingLifecycle {
    private static final System.Logger LOGGER = System.getLogger(AqIncomingLifecycle.class.getName());

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final AqResourceManager resources;
    private final String channelName;
    private final long closeNanos;

    private Phase phase = Phase.NEW;
    private volatile StopRequest stop = StopRequest.NONE;
    private Thread source;
    private ConnectorDelivery delivery;
    private boolean receiveInterrupted;
    private boolean cleanupDone;
    private Throwable cleanupFailure;

    AqIncomingLifecycle(AqRuntimeConfig config, AqResourceResolver resolver) {
        channelName = config.channelName();
        closeNanos = TimeUnit.NANOSECONDS.convert(config.closeTimeout());
        // Retry admission, generation publication and shutdown share the same lock.
        resources = new AqResourceManager(config, resolver, lock);
    }

    boolean start() {
        lock.lock();
        try {
            if (phase == Phase.CLOSED && stop != StopRequest.NONE) {
                return false;
            }
            if (phase != Phase.NEW) {
                throw new IllegalStateException("AQ incoming channel can only run once");
            }
            source = Thread.currentThread();
            transition(Phase.PREPARING);
            return true;
        } finally {
            lock.unlock();
        }
    }

    AqResources prepare() {
        AqResources initial;
        try {
            initial = resources.open();
        } catch (RuntimeException e) {
            if (stopping()) {
                return null;
            }
            throw e;
        }
        return enter(Phase.WAITING_FOR_GRAPH) ? initial : null;
    }

    boolean activate(AqResources initial) throws InterruptedException {
        if (!enter(Phase.ACTIVATING)) {
            return false;
        }
        try {
            return resources.activate(initial);
        } catch (RuntimeException e) {
            if (!recover(initial, e)) {
                throw e;
            }
            return true;
        }
    }

    AqResources ready() {
        AqResources current = resources.awaitReady();
        return current != null && enter(Phase.IDLE) ? current : null;
    }

    void awaitCapacity() throws InterruptedException {
        lock.lock();
        try {
            long remaining = TimeUnit.MILLISECONDS.toNanos(10);
            while (stop == StopRequest.NONE && remaining > 0) {
                remaining = changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    boolean beginReceive() {
        return enter(Phase.RECEIVING);
    }

    void endReceive(boolean acquired) {
        lock.lock();
        try {
            // A blocked dequeue can still return a message after drain. Settle it on this session.
            if (receiveInterrupted && stop != StopRequest.FORCE) {
                Thread.interrupted();
            }
            receiveInterrupted = false;
            transition(acquired ? Phase.HANDOFF : Phase.IDLE);
        } finally {
            lock.unlock();
        }
    }

    void published(ConnectorDelivery active) {
        boolean cancel;
        lock.lock();
        try {
            delivery = active;
            transition(Phase.PROCESSING);
            cancel = stop == StopRequest.FORCE;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (cancel) {
            active.cancel();
        }
    }

    boolean beginSettlement() {
        lock.lock();
        try {
            if (stop == StopRequest.FORCE) {
                return false;
            }
            transition(Phase.SETTLING);
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    void released() {
        lock.lock();
        try {
            delivery = null;
            if (phase != Phase.RECOVERING) {
                transition(Phase.IDLE);
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    boolean recover(AqResources failed, Throwable cause) {
        // Classifying a provider exception can invoke provider code. Recheck admission under the shared lock.
        if (!resources.canRecover(cause)) {
            return false;
        }
        lock.lock();
        try {
            if (stop != StopRequest.NONE || !resources.startRecovery(failed, cause)) {
                return false;
            }
            transition(Phase.RECOVERING);
            return true;
        } finally {
            lock.unlock();
        }
    }

    boolean stopping() {
        return stop != StopRequest.NONE;
    }

    boolean forced() {
        return stop == StopRequest.FORCE;
    }

    void drain() {
        request(StopRequest.DRAIN);
    }

    void forceClose() {
        request(StopRequest.FORCE);
    }

    void close() {
        long deadline = System.nanoTime() + closeNanos;
        drain();
        try {
            if (awaitClose(deadline)) {
                return;
            }
        } catch (InterruptedException e) {
            forceClose();
            Thread.currentThread().interrupt();
            throw new MessagingException("Interrupted while draining AQ channel " + channelName, e);
        }
        forceClose();
        throw new MessagingException("Timed out draining AQ channel " + channelName);
    }

    void finish() {
        lock.lock();
        try {
            transition(Phase.CLOSING);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        try {
            resources.closeAsync().thenAccept(this::cleanupComplete);
            awaitGracefulCleanup();
        } finally {
            lock.lock();
            try {
                source = null;
                if (cleanupDone) {
                    transition(Phase.CLOSED);
                }
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    private void awaitGracefulCleanup() {
        boolean interrupted = Thread.interrupted();
        lock.lock();
        try {
            long remaining = closeNanos;
            while (!cleanupDone && stop != StopRequest.FORCE) {
                if (remaining <= 0) {
                    throw new MessagingException("Timed out closing AQ channel " + channelName);
                }
                try {
                    remaining = changed.awaitNanos(remaining);
                } catch (InterruptedException e) {
                    interrupted = true;
                    if (stop != StopRequest.FORCE) {
                        throw new MessagingException("Interrupted while closing AQ channel " + channelName, e);
                    }
                }
            }
            reportCleanupFailure();
        } finally {
            lock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean enter(Phase next) {
        lock.lock();
        try {
            if (stop != StopRequest.NONE) {
                return false;
            }
            transition(next);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void transition(Phase next) {
        if (!phase.allows(next)) {
            throw new IllegalStateException("Invalid AQ incoming transition " + phase + " -> " + next);
        }
        phase = next;
    }

    private void request(StopRequest request) {
        ConnectorDelivery cancel = null;
        AqResources closing = null;
        lock.lock();
        try {
            if (phase == Phase.CLOSED || (request == StopRequest.DRAIN && stop != StopRequest.NONE)) {
                return;
            }
            stop = request;
            if (phase == Phase.NEW) {
                transition(Phase.CLOSED);
                return;
            }
            if (request == StopRequest.FORCE) {
                closing = resources.shutdown(true);
                cancel = delivery;
            } else if (phase != Phase.CLOSING) {
                closing = resources.stopAttempts();
            }
            if (phase != Phase.CLOSING) {
                if (source != Thread.currentThread() && !source.isInterrupted()
                        && (phase == Phase.RECEIVING || request == StopRequest.FORCE)) {
                    receiveInterrupted = phase == Phase.RECEIVING;
                    source.interrupt();
                }
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (closing != null) {
            closing.forceClose();
        }
        if (cancel != null) {
            cancel.cancel();
        }
    }

    private boolean awaitClose(long deadline) throws InterruptedException {
        ConnectorDelivery active;
        lock.lock();
        try {
            if (source == Thread.currentThread()) {
                return true;
            }
            // A handler can request close before reservation.start has returned its delivery handle.
            long remaining = deadline - System.nanoTime();
            while (phase == Phase.HANDOFF && remaining > 0) {
                remaining = changed.awaitNanos(remaining);
            }
            active = delivery;
        } finally {
            lock.unlock();
        }
        if (active != null && active.isCurrentThread()) {
            return true;
        }
        lock.lock();
        try {
            long remaining = deadline - System.nanoTime();
            while (phase != Phase.CLOSED && remaining > 0) {
                remaining = changed.awaitNanos(remaining);
            }
            if (phase != Phase.CLOSED) {
                return false;
            }
            reportCleanupFailure();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void cleanupComplete(Throwable failure) {
        boolean late;
        lock.lock();
        try {
            cleanupFailure = failure;
            cleanupDone = true;
            late = source == null || stop == StopRequest.FORCE;
            if (source == null) {
                transition(Phase.CLOSED);
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (late && failure != null) {
            // Completion can run inline on the resource owner. Never hold up shutdown on a logging provider.
            Thread.ofVirtual().name("aq-cleanup-report-" + channelName).inheritInheritableThreadLocals(false)
                    .start(() -> LOGGER.log(System.Logger.Level.ERROR, "Late AQ cleanup failure on " + channelName, failure));
        }
    }

    private void reportCleanupFailure() {
        if (cleanupFailure instanceof Error error) {
            throw error;
        }
        if (cleanupFailure != null) {
            throw new MessagingException("Cannot close AQ channel " + channelName, cleanupFailure);
        }
    }

    private enum Phase {
        NEW, PREPARING, WAITING_FOR_GRAPH, ACTIVATING, IDLE, RECEIVING, HANDOFF, PROCESSING, SETTLING, RECOVERING,
        CLOSING, CLOSED;

        boolean allows(Phase next) {
            if (next == CLOSING) {
                return this != CLOSED && this != CLOSING;
            }
            return switch (this) {
            case NEW -> next == PREPARING || next == CLOSED;
            case PREPARING -> next == WAITING_FOR_GRAPH;
            case WAITING_FOR_GRAPH -> next == ACTIVATING;
            case ACTIVATING -> next == IDLE || next == RECOVERING;
            case IDLE -> next == IDLE || next == RECEIVING || next == RECOVERING;
            case RECEIVING -> next == HANDOFF || next == IDLE;
            case HANDOFF -> next == PROCESSING || next == RECOVERING || next == SETTLING || next == IDLE;
            case PROCESSING -> next == SETTLING || next == IDLE;
            case SETTLING -> next == IDLE || next == RECOVERING || next == SETTLING;
            case RECOVERING -> next == IDLE;
            case CLOSING -> next == CLOSED;
            case CLOSED -> false;
            };
        }
    }

    private enum StopRequest {
        NONE, DRAIN, FORCE
    }
}
