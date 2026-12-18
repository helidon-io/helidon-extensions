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

import io.helidon.webclient.api.WebClient;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

class HelidonHttpClientRequestPathTest {
    @Test
    void preservesRawRequestTargetsOnTheWire() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] target = exchange.getRequestURI().toASCIIString().getBytes(StandardCharsets.US_ASCII);
                exchange.sendResponseHeaders(200, target.length);
                exchange.getResponseBody().write(target);
            }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        WebClient webClient = WebClient.builder().baseUri(origin + "/old/../base%3Fblue;tenant=one/?").build();
        try (HelidonHttpClient client = HelidonHttpClient.builder().webClient(webClient).build()) {
            String target = "/mcp/a%2Fb/c%2fd/%252F?filter=x%26y";
            for (String path : new String[]{"/mcp/a%2Fb", "/mcp/plain"}) {
                String query = "?key=a+b&flag&x=1&key=c";
                assertThat(requestTarget(client, origin + path + query), is(path + query));
            }
            assertThat(requestTarget(client, origin + target + "#local"), is(target));
            assertThat(requestTarget(client, origin + "/cafe\u0301%2Ftools"), is("/cafe%CC%81%2Ftools"));
            assertThat(requestTarget(client, origin + "/mcp/plain"), is("/mcp/plain"));
            assertThat(requestTarget(client, "/mcp/plain"), is("/base%3Fblue/mcp/plain?"));
            assertThat(requestTarget(client, "/mcp/a%2Fb"), is("/base%3Fblue/mcp/a%2Fb?"));
            assertThat(requestTarget(client, "mcp/a%2Fb?"), is("/base%3Fblue/mcp/a%2Fb?"));
            assertThat(requestTarget(client, "mcp?x=1"), is("/base%3Fblue/mcp?x=1"));
        } finally {
            webClient.closeResource();
            server.stop(0);
        }
    }

    private static String requestTarget(HelidonHttpClient client, String url) {
        HttpRequest request = HttpRequest.builder().method(HttpMethod.GET).url(url).build();
        return client.execute(request).body();
    }
}
