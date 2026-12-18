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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import io.helidon.http.HeaderNames;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.api.WebClientServiceResponse;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientProtocolConfig;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http.HttpRouting;
import io.helidon.webserver.http2.Http2Config;
import io.helidon.webserver.http2.Http2ConnectionSelector;
import io.helidon.webserver.http2.Http2Route;

import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.sse.DefaultServerSentEventParser;
import dev.langchain4j.http.client.sse.HttpResponseReceived;
import dev.langchain4j.http.client.sse.HttpStreamingEvent;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.helidon.http.Method.GET;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;

class HelidonHttpClientHttp2Test {
    private static final byte[] FIRST_EVENT = "data: first\n\n".getBytes(StandardCharsets.UTF_8);

    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private final CompletableFuture<String> streamSocket = new CompletableFuture<>();
    private final CompletableFuture<Boolean> writeRejected = new CompletableFuture<>();
    private final CompletableFuture<Thread> bodyReader = new CompletableFuture<>();
    private final CompletableFuture<Void> exchangeClosed = new CompletableFuture<>();

    private WebServer server;
    private WebClient webClient;
    private Http2Client bootstrap;
    private HelidonHttpClient adapter;
    private HttpRequest streamRequest;

    @BeforeEach
    void start() {
        server = WebServer.builder()
                .host("127.0.0.1")
                .port(0)
                .protocolsDiscoverServices(false)
                .addConnectionSelector(Http2ConnectionSelector.builder()
                        .http2Config(Http2Config.create())
                        .build())
                .routing(HttpRouting.builder()
                        .route(Http2Route.route(GET, "/sse", (request, response) -> {
                            streamSocket.complete(request.socketId());
                            response.header(HeaderNames.CONTENT_TYPE, "text/event-stream");
                            try (OutputStream output = response.outputStream()) {
                                output.write(FIRST_EVENT);
                                output.flush();
                                releaseBody.await();
                                try {
                                    output.write("data: late\n\n".getBytes(StandardCharsets.UTF_8));
                                    output.flush();
                                    writeRejected.complete(false);
                                } catch (IOException | IllegalStateException _) {
                                    writeRejected.complete(true);
                                }
                            } catch (Exception e) {
                                writeRejected.completeExceptionally(e);
                            }
                        }))
                        .route(Http2Route.route(GET, "/ping", (request, response) -> response.send(request.socketId()))))
                .build()
                .start();
        String baseUrl = "http://127.0.0.1:" + server.port();
        // Establish a prior-knowledge connection for the generic WebClient to reuse.
        bootstrap = Http2Client.builder()
                .baseUri(baseUrl)
                .shareConnectionCache(true)
                .protocolConfig(protocol -> protocol.priorKnowledge(true))
                .build();
        try (var response = bootstrap.get("/ping").request()) {
            assertThat(response.protocolId(), is(Http2Client.PROTOCOL_ID));
            response.as(String.class);
        }
        webClient = WebClient.builder()
                .baseUri(baseUrl)
                .addProtocolConfig(Http2ClientProtocolConfig.builder().priorKnowledge(true).build())
                .addProtocolPreference(Http2Client.PROTOCOL_ID)
                .addService((chain, request) -> {
                    var response = chain.proceed(request);
                    if (!"/sse".equals(request.uri().path().path())) {
                        return response;
                    }
                    request.whenComplete().whenComplete((_, _) -> exchangeClosed.complete(null));
                    InputStream body = new FilterInputStream(response.inputStream().orElseThrow()) {
                        private int consumed;

                        @Override
                        public int read(byte[] bytes, int offset, int length) throws IOException {
                            if (consumed == FIRST_EVENT.length) {
                                bodyReader.complete(Thread.currentThread());
                            }
                            int count = super.read(bytes, offset, length);
                            if (count > 0) {
                                consumed += count;
                            }
                            return count;
                        }
                    };
                    return WebClientServiceResponse.builder().from(response).inputStream(body).build();
                })
                .build();
        adapter = HelidonHttpClient.builder().webClient(webClient).build();
        streamRequest = HttpRequest.builder().method(HttpMethod.GET).url(baseUrl + "/sse").build();
    }

    @AfterEach
    void stop() {
        releaseBody.countDown();
        if (adapter != null) {
            adapter.close();
        }
        if (webClient != null) {
            webClient.closeResource();
        }
        if (bootstrap != null) {
            bootstrap.closeResource();
        }
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void cancellationClosesNativeStreamAndKeepsConnectionUsable() throws Exception {
        RecordingSubscriber subscriber = new RecordingSubscriber();
        adapter.stream(streamRequest, new DefaultServerSentEventParser()).subscribe(subscriber);
        Flow.Subscription subscription = subscriber.subscription.get(5, TimeUnit.SECONDS);
        subscription.request(Long.MAX_VALUE);
        assertThat(subscriber.next(), instanceOf(HttpResponseReceived.class));
        assertThat(((ServerSentEvent) subscriber.next()).data(), is("first"));

        Thread worker = bodyReader.get(5, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (LockSupport.getBlocker(worker) == null) {
            assertThat("reader must block waiting for the next DATA frame", System.nanoTime() < deadline, is(true));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        subscription.cancel();
        assertThat("stream worker exits while the server body is open", worker.join(Duration.ofSeconds(5)), is(true));
        assertStreamClosed();
        assertThat(subscriber.terminal.isEmpty(), is(true));
        assertThat(subscriber.events.isEmpty(), is(true));
    }

    @Test
    void shutdownReleasesAsyncExchangeBeforeCancellationCallback() throws Exception {
        var result = adapter.executeAsync(streamRequest);
        bodyReader.get(5, TimeUnit.SECONDS);
        var callback = result.handle((_, error) -> {
            assertThat(error, instanceOf(CancellationException.class));
            return exchangeClosed.orTimeout(5, TimeUnit.SECONDS).join();
        });
        Thread shutdown = Thread.ofVirtual().start(adapter::close);
        callback.get(10, TimeUnit.SECONDS);
        assertThat(shutdown.join(Duration.ofSeconds(5)), is(true));
        assertStreamClosed();
    }

    private void assertStreamClosed() throws Exception {
        // A request on the same connection orders the server's probe write after cancellation.
        try (var response = webClient.get("/ping").request()) {
            assertThat(response.protocolId(), is(Http2Client.PROTOCOL_ID));
            assertThat(response.as(String.class), is(streamSocket.get(5, TimeUnit.SECONDS)));
        }
        releaseBody.countDown();
        assertThat("server write to cancelled stream", writeRejected.get(5, TimeUnit.SECONDS), is(true));
    }

    private static final class RecordingSubscriber implements Flow.Subscriber<HttpStreamingEvent> {
        private final CompletableFuture<Flow.Subscription> subscription = new CompletableFuture<>();
        private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        private final BlockingQueue<Object> terminal = new LinkedBlockingQueue<>();

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription.complete(subscription);
        }

        @Override
        public void onNext(HttpStreamingEvent item) {
            events.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            terminal.add(throwable);
        }

        @Override
        public void onComplete() {
            terminal.add("complete");
        }

        private Object next() throws InterruptedException {
            Object event = events.poll(5, TimeUnit.SECONDS);
            assertThat("next event; terminal=" + terminal.peek(), event, notNullValue());
            return event;
        }
    }
}
