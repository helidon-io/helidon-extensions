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

package io.helidon.extensions.langchain4j.httpclient;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.UnaryOperator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParsingHandle;
import dev.langchain4j.http.client.sse.HttpErrorResponseReceived;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HelidonHttpClientStreamTest {
    private static final int BURST_EVENTS = 17_000;

    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private final AtomicReference<Thread> workerThread = new AtomicReference<>();
    private final CountDownLatch bodyBytesRead = new CountDownLatch(1);
    private HttpServer server;
    private ExecutorService serverExecutor;
    private WebClient webClient;
    private HelidonHttpClient client;

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) {
            client.close();
        }
        if (webClient != null) {
            webClient.closeResource();
        }
        if (server != null) {
            server.stop(0);
        }
        if (serverExecutor != null) {
            serverExecutor.close();
        }
        assertThat("server handler", serverFailure.get(), is((Throwable) null));
    }

    @Test
    void response_headers_precede_custom_parser_event_with_split_utf8() throws Exception {
        byte[] body = "data: Příliš 🦙\n\n".getBytes(StandardCharsets.UTF_8);
        int split = "data: Příliš ".getBytes(StandardCharsets.UTF_8).length + 2;
        CountDownLatch releaseSecondChunk = new CountDownLatch(1);
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("X-Proof", "header-first");
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write(body, 0, split);
                output.flush();
                await(releaseSecondChunk);
                output.write(body, split, body.length - split);
            }
        });
        startClient();
        TrackingParser parser = new TrackingParser(split);
        RecordingSubscriber subscriber = new RecordingSubscriber();
        try {
            client.stream(request("/stream"), parser).subscribe(subscriber);
            subscriber.request(1);
            Object first = subscriber.next();
            assertThat(first instanceof HttpResponseReceived, is(true));
            HttpResponseReceived received = (HttpResponseReceived) first;
            assertThat(received.response().statusCode(), is(200));
            assertThat(hasHeader(received.response().headers(), "X-Proof", "header-first"), is(true));
            subscriber.request(1);
            assertThat("parser received the first two emoji bytes",
                       parser.splitReached.await(5, TimeUnit.SECONDS), is(true));
            releaseSecondChunk.countDown();

            Object second = subscriber.next();
            assertThat(second instanceof ServerSentEvent, is(true));
            assertThat(((ServerSentEvent) second).data(), is("custom:Příliš 🦙"));
            assertThat(subscriber.next(), is(RecordingSubscriber.COMPLETE));
            assertThat(parser.flushes.get(), is(1));
        } finally {
            releaseSecondChunk.countDown();
        }
    }

    @Test
    void downstream_demand_pauses_a_burst_without_losing_events() throws Exception {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            StringBuilder body = new StringBuilder(BURST_EVENTS * 14);
            for (int i = 0; i < BURST_EVENTS; i++) {
                body.append("data: ").append(i).append("\n\n");
            }
            try (var output = exchange.getResponseBody()) {
                output.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        startClient(response -> {
            try (var body = response.inputStream().orElseThrow()) {
                return WebClientServiceResponse.builder(response)
                        .inputStream(new ByteArrayInputStream(body.readAllBytes()))
                        .build();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        RecordingSubscriber subscriber = new RecordingSubscriber(2, false);

        client.stream(request("/burst"), new DefaultServerSentEventParser()).subscribe(subscriber);
        awaitPausedBurst(subscriber, 2);
        assertThat(subscriber.next() instanceof HttpResponseReceived, is(true));
        assertThat(((ServerSentEvent) subscriber.next()).data(), is("0"));
        subscriber.request(1);
        awaitPausedBurst(subscriber, 1);
        assertThat(((ServerSentEvent) subscriber.next()).data(), is("1"));
        subscriber.request(BURST_EVENTS - 2);

        for (int i = 2; i < BURST_EVENTS; i++) {
            assertThat(((ServerSentEvent) subscriber.next()).data(), is(Integer.toString(i)));
        }
        assertThat(subscriber.next(), is(RecordingSubscriber.COMPLETE));
        assertThat(subscriber.failure.get(), is((Throwable) null));
    }

    @Test
    void cancelling_silent_body_returns_promptly_and_does_not_signal() throws Exception {
        CountDownLatch releaseBody = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        startServer(exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    output.write("data: partial".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    await(releaseBody);
                    output.write("\ndata: late\n\n".getBytes(StandardCharsets.UTF_8));
                } catch (IOException _) {
                    // A cancelled client may close the socket before this write.
                }
            } finally {
                handlerFinished.countDown();
            }
        });
        startClientWithObservedBody();
        RecordingSubscriber subscriber = new RecordingSubscriber();
        try {
            client.stream(request("/silent"), new DefaultServerSentEventParser()).subscribe(subscriber);
            subscriber.request(1);
            assertThat(subscriber.next() instanceof HttpResponseReceived, is(true));
            subscriber.request(1);

            awaitBlockedBodyRead(releaseBody);

            CompletableFuture<Void> cancellation = CompletableFuture.runAsync(subscriber::cancel);
            cancellation.get(5, TimeUnit.SECONDS);
            Thread worker = workerThread.get();
            assertThat(worker, notNullValue());
            assertThat(worker.isVirtual(), is(true));
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat(subscriber.events.poll(150, TimeUnit.MILLISECONDS), is((Object) null));
            assertThat(subscriber.failure.get(), is((Throwable) null));
        } finally {
            releaseBody.countDown();
        }
        assertThat(handlerFinished.await(5, TimeUnit.SECONDS), is(true));
    }

    @Test
    void closing_adapter_cancels_silent_body_and_preserves_borrowed_web_client() throws Exception {
        CountDownLatch releaseBody = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        startServer(exchange -> {
            if ("/ping".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 200, "still usable");
                return;
            }
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    output.write("data: partial".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    await(releaseBody);
                    output.write("\ndata: late\n\n".getBytes(StandardCharsets.UTF_8));
                } catch (IOException _) {
                    // The adapter closes its response and releases the socket.
                }
            } finally {
                handlerFinished.countDown();
            }
        });
        startClientWithObservedBody();
        RecordingSubscriber subscriber = new RecordingSubscriber();
        try {
            client.stream(request("/silent"), new DefaultServerSentEventParser()).subscribe(subscriber);
            subscriber.request(1);
            assertThat(subscriber.next() instanceof HttpResponseReceived, is(true));
            subscriber.request(1);

            awaitBlockedBodyRead(releaseBody);

            CompletableFuture<Void> close = CompletableFuture.runAsync(client::close);
            close.get(5, TimeUnit.SECONDS);
            Thread worker = workerThread.get();
            assertThat(worker, notNullValue());
            assertThat(worker.isVirtual(), is(true));
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat(subscriber.events.poll(150, TimeUnit.MILLISECONDS), is((Object) null));
            assertThat(subscriber.failure.get(), is((Throwable) null));

            try (var response = webClient.get("/ping").request()) {
                assertThat(response.status().code(), is(200));
                assertThat(new String(response.inputStream().readAllBytes(), StandardCharsets.UTF_8), is("still usable"));
            }
        } finally {
            releaseBody.countDown();
        }
        assertThat(handlerFinished.await(5, TimeUnit.SECONDS), is(true));
    }

    @Test
    void cancelling_before_response_headers_interrupts_the_native_worker() throws Exception {
        verifyPreHeaderCancellation(false);
    }

    @Test
    void closing_adapter_before_response_headers_interrupts_the_native_worker() throws Exception {
        verifyPreHeaderCancellation(true);
    }

    @Test
    void invalid_demand_fails_stream_without_a_second_signal() throws Exception {
        RecordingSubscriber subscriber = new RecordingSubscriber(true);

        subscribeWithoutDispatch(subscriber, false);

        Object signal = subscriber.events.poll();
        assertThat(signal, instanceOf(IllegalArgumentException.class));
        assertThat(subscriber.events.isEmpty(), is(true));
        assertThat(subscriber.failure.get(), is(signal));
    }

    @Test
    void invalidDemandFromAnotherThreadWaitsToSignalUntilOnSubscribeReturns() throws Exception {
        List<Object> callbacks = new CopyOnWriteArrayList<>();
        subscribeWithoutDispatch(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                callbacks.add("subscribe");
                Thread requester = Thread.ofVirtual()
                        .inheritInheritableThreadLocals(false)
                        .start(() -> subscription.request(0));
                try {
                    assertThat("invalid request returned during onSubscribe",
                               requester.join(Duration.ofSeconds(5)), is(true));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                callbacks.add("subscribed");
            }

            @Override
            public void onNext(HttpStreamingEvent event) {
                callbacks.add(event);
            }

            @Override
            public void onError(Throwable error) {
                callbacks.add(error.getClass());
            }

            @Override
            public void onComplete() {
                callbacks.add("complete");
            }
        }, false);

        assertThat(callbacks, is(List.of("subscribe", "subscribed", IllegalArgumentException.class)));
    }

    @Test
    void closing_before_subscription_does_not_start_a_cold_http_request() throws Exception {
        RecordingSubscriber subscriber = new RecordingSubscriber();

        subscribeWithoutDispatch(subscriber, true);

        assertThat(subscriber.events.poll(), instanceOf(IllegalStateException.class));
    }

    @Test
    void cancelling_execute_async_stops_the_silent_virtual_worker() throws Exception {
        CountDownLatch responseSent = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        startServer(exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                try (var output = exchange.getResponseBody()) {
                    output.write("partial".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    responseSent.countDown();
                    await(releaseBody);
                    output.write("late".getBytes(StandardCharsets.UTF_8));
                } catch (IOException _) {
                    // Cancellation can close the socket before the server writes.
                }
            } finally {
                handlerFinished.countDown();
            }
        });
        startClientWithObservedBody();
        try {
            CompletableFuture<?> result = client.executeAsync(request("/silent"));
            assertThat(responseSent.await(5, TimeUnit.SECONDS), is(true));

            awaitBlockedBodyRead(releaseBody);

            CompletableFuture.runAsync(() -> result.cancel(true)).get(5, TimeUnit.SECONDS);

            Thread worker = workerThread.get();
            assertThat(worker, notNullValue());
            assertThat(worker.isVirtual(), is(true));
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat(result.isCancelled(), is(true));
        } finally {
            releaseBody.countDown();
        }
        assertThat(handlerFinished.await(5, TimeUnit.SECONDS), is(true));
    }

    @Test
    void subscriber_failure_terminates_the_stream_worker() throws Exception {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            respond(exchange, 200, "data: unobserved\n\n");
        });
        startClient();
        IllegalStateException consumerFailure = new IllegalStateException("consumer failed");
        CountDownLatch invoked = new CountDownLatch(1);
        AtomicInteger events = new AtomicInteger();
        AtomicInteger terminalSignals = new AtomicInteger();
        client.stream(request("/subscriber-failure"), new DefaultServerSentEventParser())
                .subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(HttpStreamingEvent item) {
                        events.incrementAndGet();
                        invoked.countDown();
                        throw consumerFailure;
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        terminalSignals.incrementAndGet();
                    }

                    @Override
                    public void onComplete() {
                        terminalSignals.incrementAndGet();
                    }
                });

        assertThat(invoked.await(5, TimeUnit.SECONDS), is(true));
        assertThat(events.get(), is(1));
        Thread worker = workerThread.get();
        assertThat(worker, notNullValue());
        assertThat(worker.join(Duration.ofSeconds(5)), is(true));
        assertThat(terminalSignals.get(), is(0));
    }

    @Test
    void legacy_listener_receives_both_parser_event_overloads_in_order() throws Exception {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            respond(exchange, 200, "payload");
        });
        startClient();
        List<String> callbacks = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        client.execute(request("/listener"), legacyParser(), new ServerSentEventListener() {
            @Override
            public void onOpen(SuccessfulHttpResponse response) {
                callbacks.add("open");
            }

            @Override
            public void onEvent(ServerSentEvent event) {
                callbacks.add("one:" + event.data());
            }

            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                callbacks.add("two:" + event.data());
            }

            @Override
            public void onError(Throwable error) {
                callbacks.add("error");
                completed.countDown();
            }

            @Override
            public void onClose() {
                callbacks.add("close");
                completed.countDown();
            }
        });

        assertThat(completed.await(5, TimeUnit.SECONDS), is(true));
        assertThat(callbacks, is(List.of("open", "one:first", "two:second", "close")));
        Thread worker = workerThread.get();
        assertThat(worker, notNullValue());
        assertThat(worker.join(Duration.ofSeconds(5)), is(true));
    }

    @Test
    void failing_legacy_listener_receives_no_later_callback() throws Exception {
        verifyListenerFailure(legacyParser());
    }

    @Test
    void legacyListenerFailureReportedByParserEndsDelivery() throws Exception {
        verifyListenerFailure((body, listener) -> {
            try {
                legacyParser().parse(body, listener);
            } catch (IllegalStateException e) {
                listener.onError(e);
            }
        });
    }

    @Test
    void errorHeadCancellationStopsWorkerBeforeErrorBodyEnds() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        startErrorServer(release, new CountDownLatch(1));
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber(1, true);
        try {
            client.stream(request("/error"), new DefaultServerSentEventParser()).subscribe(subscriber);
            HttpErrorResponseReceived head = (HttpErrorResponseReceived) subscriber.next();
            assertThat(head.statusCode(), is(401));
            assertThat(head.headers().get("www-authenticate"), is(List.of("Bearer realm=\"test\"")));
            Thread worker = workerThread.get();
            assertThat(worker, notNullValue());
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat("server error body is still open", release.getCount(), is(1L));
            assertThat(subscriber.failure.get(), is((Throwable) null));
            assertThat(subscriber.events.isEmpty(), is(true));
        } finally {
            release.countDown();
        }
    }

    @Test
    void ignoredErrorHeadPreservesFullBodyWithoutAdditionalDemand() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        startErrorServer(release, new CountDownLatch(1));
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber(1, false);
        try {
            client.stream(request("/error"), new DefaultServerSentEventParser()).subscribe(subscriber);
            assertThat(subscriber.next() instanceof HttpErrorResponseReceived, is(true));
            assertThat(subscriber.failure.get(), is((Throwable) null));
            release.countDown();
            HttpException error = (HttpException) subscriber.next();
            assertThat(error.statusCode(), is(401));
            assertThat(error.getMessage(), is("denied: details"));
        } finally {
            release.countDown();
        }
    }

    @Test
    void zeroDemandStillReceivesTerminalErrorWithoutAdvisory() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch headersSent = new CountDownLatch(1);
        startErrorServer(release, headersSent);
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber();
        try {
            client.stream(request("/error"), new DefaultServerSentEventParser()).subscribe(subscriber);
            assertThat(headersSent.await(5, TimeUnit.SECONDS), is(true));
            release.countDown();
            HttpException error = (HttpException) subscriber.next();
            assertThat(error.statusCode(), is(401));
            assertThat(error.getMessage(), is("denied: details"));
            assertThat(subscriber.events.isEmpty(), is(true));
        } finally {
            release.countDown();
        }
    }

    @Test
    void truncatedErrorBodyPreservesStatusWithoutDemand() throws Exception {
        startTruncatedErrorServer();
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber();
        client.stream(request("/error"), new DefaultServerSentEventParser()).subscribe(subscriber);

        assertTruncatedError(subscriber.next());
    }

    @Test
    void truncatedErrorBodyPreservesStatusAfterAdvisory() throws Exception {
        startTruncatedErrorServer();
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber(1, false);
        client.stream(request("/error"), new DefaultServerSentEventParser()).subscribe(subscriber);

        HttpErrorResponseReceived head = (HttpErrorResponseReceived) subscriber.next();
        assertThat(head.statusCode(), is(503));
        assertTruncatedError(subscriber.next());
    }

    @Test
    void truncatedErrorBodyPreservesStatusForListener() throws Exception {
        startTruncatedErrorServer();
        startClient();
        CompletableFuture<Throwable> failed = new CompletableFuture<>();
        client.execute(request("/error"), new DefaultServerSentEventParser(), failed::complete);

        assertTruncatedError(failed.get(5, TimeUnit.SECONDS));
    }

    @Test
    void truncatedErrorBodyPreservesStatusForBlockingRequest() throws Exception {
        startTruncatedErrorServer();
        startClient();

        assertTruncatedError(assertThrows(HttpException.class, () -> client.execute(request("/error"))));
    }

    @Test
    void truncatedErrorBodyPreservesStatusForAsyncRequest() throws Exception {
        startTruncatedErrorServer();
        startClient();

        var result = client.executeAsync(request("/error"));
        var failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        assertTruncatedError(failure.getCause());
    }

    @Test
    void largeErrorBodyIsLimitedForBlockingAndAsyncRequests() throws Exception {
        assertErrorBody("é".repeat(40_000), "é".repeat(32_768));
    }

    @Test
    void shortErrorBodyIsPreservedForBlockingAndAsyncRequests() throws Exception {
        String body = "Service unavailable";
        assertErrorBody(body, body);
    }

    private static void assertTruncatedError(Object terminal) {
        assertThat(terminal, instanceOf(HttpException.class));
        HttpException error = (HttpException) terminal;
        assertThat(error.statusCode(), is(503));
        assertThat("error body read failure", error.getCause(), notNullValue());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IOException("server latch timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static boolean hasHeader(Map<String, List<String>> headers, String name, String value) {
        return headers.entrySet().stream()
                .anyMatch(entry -> entry.getKey().equalsIgnoreCase(name) && entry.getValue().contains(value));
    }

    private static ServerSentEventParser legacyParser() {
        return new ServerSentEventParser() {
            @Override
            public void parse(InputStream body, ServerSentEventListener listener) {
                try {
                    body.readAllBytes();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                listener.onEvent(new ServerSentEvent(null, "first"));
                listener.onEvent(
                        new ServerSentEvent(null, "second"),
                        new ServerSentEventContext(new DefaultServerSentEventParsingHandle(body)));
            }
        };
    }

    private void assertErrorBody(String body, String expected) throws Exception {
        startServer(exchange -> {
            try {
                respond(exchange, 503, body);
            } catch (IOException e) {
                // The client may close the connection after reading the diagnostic prefix.
                if (body.equals(expected)) {
                    throw e;
                }
            }
        });
        startClient();

        var failure = assertThrows(HttpException.class, () -> client.execute(request("/error")));
        assertThat(failure.statusCode(), is(503));
        assertThat(failure.getMessage(), is(expected));

        var result = client.executeAsync(request("/error"));
        var asyncFailure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        assertThat(asyncFailure.getCause(), instanceOf(HttpException.class));
        var error = (HttpException) asyncFailure.getCause();
        assertThat(error.statusCode(), is(503));
        assertThat(error.getMessage(), is(expected));
    }

    private void verifyListenerFailure(ServerSentEventParser parser) throws Exception {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            respond(exchange, 200, "payload");
        });
        startClient();
        List<String> callbacks = new CopyOnWriteArrayList<>();
        CountDownLatch failed = new CountDownLatch(1);

        client.execute(request("/listener-failure"), parser, new ServerSentEventListener() {
            @Override
            public void onOpen(SuccessfulHttpResponse response) {
                callbacks.add("open");
            }

            @Override
            public void onEvent(ServerSentEvent event) {
                callbacks.add("event");
                failed.countDown();
                throw new IllegalStateException("listener failed");
            }

            @Override
            public void onError(Throwable error) {
                callbacks.add("error");
            }

            @Override
            public void onClose() {
                callbacks.add("close");
            }
        });

        assertThat(failed.await(5, TimeUnit.SECONDS), is(true));
        Thread worker = workerThread.get();
        assertThat(worker, notNullValue());
        assertThat(worker.join(Duration.ofSeconds(5)), is(true));
        assertThat(callbacks, is(List.of("open", "event")));
    }

    private void startServer(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Throwable failure) {
                serverFailure.compareAndSet(null, failure);
                if (failure instanceof IOException ioException) {
                    throw ioException;
                }
                throw new IOException(failure);
            }
        });
        server.start();
    }

    private void startTruncatedErrorServer() throws IOException {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Connection", "close");
            exchange.sendResponseHeaders(503, 10);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            exchange.close(); // Deliberately close after one of the ten advertised bytes.
        });
    }

    private void startErrorServer(CountDownLatch release, CountDownLatch headersSent) throws IOException {
        startServer(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"test\"");
            exchange.sendResponseHeaders(401, 0);
            try (var output = exchange.getResponseBody()) {
                output.write("denied".getBytes(StandardCharsets.UTF_8));
                output.flush();
                headersSent.countDown();
                await(release);
                output.write(": details".getBytes(StandardCharsets.UTF_8));
            } catch (IOException _) {
                // Cancellation from the error-head callback may already have closed this connection.
            }
        });
    }

    private void subscribeWithoutDispatch(Flow.Subscriber<HttpStreamingEvent> subscriber, boolean closeBeforeSubscribe)
            throws Exception {
        var requests = new AtomicInteger();
        webClient = WebClient.create(builder -> builder
                .servicesDiscoverServices(false)
                .addService((_, _) -> {
                    workerThread.set(Thread.currentThread());
                    requests.incrementAndGet();
                    throw new IllegalStateException("Stopped at WebClient dispatch");
                }));
        client = HelidonHttpClient.builder().webClient(webClient).build();
        var request = HttpRequest.builder().method(HttpMethod.GET).url("http://localhost/stream").build();

        // The adapter creates its virtual thread with default inheritance. childValue runs on the
        // subscribing thread during construction, even if the worker has not been scheduled yet.
        var workers = new AtomicInteger();
        var probe = new InheritableThreadLocal<AtomicInteger>() {
            @Override
            protected AtomicInteger childValue(AtomicInteger counter) {
                counter.incrementAndGet();
                return counter;
            }
        };
        probe.set(workers);
        try {
            // Verify that the probe actually observes a normal subscription before trusting a zero count.
            var control = new RecordingSubscriber(1, false);
            client.stream(request, new DefaultServerSentEventParser()).subscribe(control);
            assertThat(control.next(), instanceOf(Throwable.class));
            assertThat(requests.getAndSet(0), is(1));
            assertThat(workerThread.get().join(Duration.ofSeconds(5)), is(true));
            assertThat("worker probe observed the control", workers.getAndSet(0) > 0, is(true));
            var publisher = client.stream(request, new DefaultServerSentEventParser());
            if (closeBeforeSubscribe) {
                client.close();
            }
            publisher.subscribe(subscriber);
        } finally {
            probe.remove();
        }
        assertThat("stream workers created", workers.get(), is(0));
        assertThat("WebClient requests", requests.get(), is(0));
    }

    private void startClient() {
        startClient(UnaryOperator.identity());
    }

    private void startClientWithObservedBody() {
        startClient(response -> response.inputStream()
                .map(body -> WebClientServiceResponse.builder(response)
                        .inputStream(new ObservedInputStream(body, bodyBytesRead))
                        .build())
                .orElse(response));
    }

    private void startClient(UnaryOperator<WebClientServiceResponse> decorate) {
        webClient = WebClient.create(builder -> builder
                .baseUri(baseUrl())
                .servicesDiscoverServices(false)
                .addService((chain, request) -> {
                    workerThread.compareAndSet(null, Thread.currentThread());
                    return decorate.apply(chain.proceed(request));
                }));
        client = HelidonHttpClient.builder().webClient(webClient).build();
    }

    private void awaitPausedBurst(RecordingSubscriber subscriber, int requested) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            // The body is buffered. Give delivery a chance to consume the available credits before replenishing.
            if (subscriber.events.size() >= requested) {
                Thread deliveryThread = subscriber.deliveryThread;
                Thread.State state = deliveryThread.getState();
                if (deliveryThread == Thread.currentThread()
                        || state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING
                        || state == Thread.State.TERMINATED) {
                    assertThat("signals delivered for requested credits", subscriber.events.size(), is(requested));
                    return;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        throw new AssertionError("stream did not pause after " + requested + " signals");
    }

    private void awaitBlockedBodyRead(CountDownLatch releaseBody) throws InterruptedException {
        assertThat("native body bytes consumed", bodyBytesRead.await(5, TimeUnit.SECONDS), is(true));
        Thread worker = workerThread.get();
        assertThat(worker, notNullValue());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        StackTraceElement[] stack = new StackTraceElement[0];
        Thread.State state = worker.getState();
        while (System.nanoTime() < deadline) {
            state = worker.getState();
            stack = worker.getStackTrace();
            boolean delegateRead = false;
            for (StackTraceElement frame : stack) {
                if (frame.getClassName().equals(ObservedInputStream.class.getName()) && frame.getMethodName().equals("read")) {
                    if (delegateRead && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                            && (worker.getState() == Thread.State.WAITING || worker.getState() == Thread.State.TIMED_WAITING)) {
                        assertThat("server still holds the body open", releaseBody.getCount(), is(1L));
                        return;
                    }
                    break;
                }
                if (frame.getMethodName().equals("read")) {
                    delegateRead = true;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        throw new AssertionError("worker did not block in the native body read; state=" + state
                                         + ", stack=" + Arrays.toString(stack));
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private HttpRequest request(String path) {
        return HttpRequest.builder().method(HttpMethod.GET).url(baseUrl() + path).build();
    }

    private void verifyPreHeaderCancellation(boolean closeAdapter) throws Exception {
        CountDownLatch requestSeen = new CountDownLatch(1);
        CountDownLatch releaseHeaders = new CountDownLatch(1);
        CountDownLatch handlerFinished = new CountDownLatch(1);
        startServer(exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                requestSeen.countDown();
                await(releaseHeaders);
                try {
                    respond(exchange, 200, "late");
                } catch (IOException _) {
                    // The cancelled request may close before headers are written.
                }
            } finally {
                handlerFinished.countDown();
            }
        });
        startClient();
        RecordingSubscriber subscriber = new RecordingSubscriber();
        try {
            client.stream(request("/before-headers"), new DefaultServerSentEventParser()).subscribe(subscriber);
            subscriber.request(1);
            assertThat(requestSeen.await(5, TimeUnit.SECONDS), is(true));

            CompletableFuture.runAsync(closeAdapter ? client::close : subscriber::cancel).get(5, TimeUnit.SECONDS);

            Thread worker = workerThread.get();
            assertThat(worker, notNullValue());
            assertThat(worker.isVirtual(), is(true));
            assertThat(worker.join(Duration.ofSeconds(5)), is(true));
            assertThat(subscriber.events.poll(150, TimeUnit.MILLISECONDS), is((Object) null));
            assertThat(subscriber.failure.get(), is((Throwable) null));
        } finally {
            releaseHeaders.countDown();
        }
        assertThat(handlerFinished.await(5, TimeUnit.SECONDS), is(true));
    }

    private static final class ObservedInputStream extends FilterInputStream {
        private final CountDownLatch bytesRead;

        private ObservedInputStream(InputStream delegate, CountDownLatch bytesRead) {
            super(delegate);
            this.bytesRead = bytesRead;
        }

        @Override
        public int read() throws IOException {
            int result = in.read();
            if (result >= 0) {
                bytesRead.countDown();
            }
            return result;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int result = in.read(bytes, offset, length);
            if (result > 0) {
                bytesRead.countDown();
            }
            return result;
        }
    }

    private static final class TrackingParser implements ServerSentEventParser {
        private final DefaultServerSentEventParser delegate = new DefaultServerSentEventParser();
        private final AtomicInteger flushes = new AtomicInteger();
        private final CountDownLatch splitReached = new CountDownLatch(1);
        private final int split;

        private TrackingParser(int split) {
            this.split = split;
        }

        @Override
        public void parse(InputStream body, ServerSentEventListener listener) {
            throw new AssertionError("stream must use the supplied incremental parser");
        }

        @Override
        public Incremental incremental() {
            Incremental parser = delegate.incremental();
            return new Incremental() {
                private int bytesFed;

                @Override
                public List<ServerSentEvent> feed(ByteBuffer bytes) {
                    bytesFed += bytes.remaining();
                    var events = parser.feed(bytes);
                    if (bytesFed == split) {
                        splitReached.countDown();
                    }
                    return events.stream()
                            .map(event -> new ServerSentEvent(event.event(), "custom:" + event.data()))
                            .toList();
                }

                @Override
                public List<ServerSentEvent> flush() {
                    flushes.incrementAndGet();
                    return parser.flush().stream()
                            .map(event -> new ServerSentEvent(event.event(), "custom:" + event.data()))
                            .toList();
                }
            };
        }
    }

    private static final class RecordingSubscriber implements Flow.Subscriber<HttpStreamingEvent> {
        private static final Object COMPLETE = new Object();

        private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        private final AtomicLong credits = new AtomicLong();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final boolean invalidOnSubscribe;
        private final long initialDemand;
        private final boolean cancelOnErrorHead;
        private volatile Thread deliveryThread;
        private Flow.Subscription subscription;

        private RecordingSubscriber() {
            this(false);
        }

        private RecordingSubscriber(boolean invalidOnSubscribe) {
            this.invalidOnSubscribe = invalidOnSubscribe;
            this.initialDemand = 0;
            this.cancelOnErrorHead = false;
        }

        private RecordingSubscriber(long initialDemand, boolean cancelOnErrorHead) {
            this.invalidOnSubscribe = false;
            this.initialDemand = initialDemand;
            this.cancelOnErrorHead = cancelOnErrorHead;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (invalidOnSubscribe) {
                subscription.request(0);
            } else if (initialDemand > 0) {
                request(initialDemand);
            }
        }

        @Override
        public void onNext(HttpStreamingEvent item) {
            deliveryThread = Thread.currentThread();
            if (credits.getAndDecrement() <= 0) {
                var error = new AssertionError("onNext delivered without subscriber demand");
                failure.compareAndSet(null, error);
                events.add(error);
                return;
            }
            events.add(item);
            if (cancelOnErrorHead && item instanceof HttpErrorResponseReceived) {
                subscription.cancel();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            failure.set(throwable);
            events.add(throwable);
        }

        @Override
        public void onComplete() {
            events.add(COMPLETE);
        }

        private void request(long count) {
            assertThat(subscription, notNullValue());
            credits.addAndGet(count);
            subscription.request(count);
        }

        private void cancel() {
            assertThat(subscription, notNullValue());
            subscription.cancel();
        }

        private Object next() throws InterruptedException {
            Object next = events.poll(10, TimeUnit.SECONDS);
            assertThat("next streaming event; failure=" + failure.get(), next, notNullValue());
            return next;
        }
    }
}
