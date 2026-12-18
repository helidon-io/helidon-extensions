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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import io.helidon.webclient.api.WebClient;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.nullValue;
import static org.hamcrest.MatcherAssert.assertThat;

class HelidonHttpClientBlockingShutdownTest {
    @Test
    void shutdownCannotInterruptCallerAfterExecuteReturns() throws Exception {
        CountDownLatch responseFinished = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        CountDownLatch responseReleased = new CountDownLatch(1);
        CompletableFuture<Void> releaseInterrupt = new CompletableFuture<>();
        AtomicBoolean returned = new AtomicBoolean();
        AtomicBoolean lateInterrupt = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();
        WebClient webClient = WebClient.builder()
                .addService((chain, request) -> {
                    request.whenComplete().whenComplete((_, _) -> {
                        responseFinished.countDown();
                        try {
                            releaseResponse.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            responseReleased.countDown();
                        }
                    });
                    return chain.proceed(request);
                })
                .build();
        HelidonHttpClient client = HelidonHttpClient.builder().webClient(webClient).build();
        HttpRequest request = HttpRequest.builder().method(HttpMethod.GET)
                .url("http://127.0.0.1:" + server.getAddress().getPort() + "/").build();
        Thread caller = new Thread(() -> {
            try {
                assertThat(client.execute(request).body(), is("ok"));
            } catch (Throwable e) {
                failure.set(e);
            } finally {
                returned.set(true);
            }
        }) {
            @Override
            public void interrupt() {
                releaseInterrupt.join();
                if (returned.get()) {
                    lateInterrupt.set(true);
                }
                super.interrupt();
            }
        };
        Thread shutdown = Thread.ofVirtual().unstarted(client::close);
        try {
            caller.start();
            assertThat("response consumed", responseFinished.await(5, TimeUnit.SECONDS), is(true));
            shutdown.start();
            // Shutdown can finish without interrupting, or wait for the caller or for interrupt delivery.
            awaitParkOrExit(shutdown);
            releaseResponse.countDown();
            assertThat("response callback released", responseReleased.await(5, TimeUnit.SECONDS), is(true));
            // After leaving the response callback the caller has no more harness waits.
            // If execute lets it escape a pending interrupt, let it exit before delivering that interrupt.
            awaitParkOrExit(caller);
            releaseInterrupt.complete(null);
            assertThat("shutdown exits", shutdown.join(Duration.ofSeconds(5)), is(true));
            assertThat("caller exits", caller.join(Duration.ofSeconds(5)), is(true));
            assertThat(failure.get(), nullValue());
            assertThat("interrupt delivered after execute returned", lateInterrupt.get(), is(false));
        } finally {
            releaseResponse.countDown();
            releaseInterrupt.complete(null);
            caller.join(5000);
            shutdown.join(5000);
            client.close();
            webClient.closeResource();
            server.stop(0);
        }
    }

    private static void awaitParkOrExit(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive() && LockSupport.getBlocker(thread) == null) {
            assertThat("thread must park or exit", System.nanoTime() - deadline < 0, is(true));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }
}
