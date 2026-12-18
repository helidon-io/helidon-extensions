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

package io.helidon.extensions.langchain4j;

import java.time.Duration;

import io.helidon.builder.api.Prototype;
import io.helidon.config.Config;
import io.helidon.webclient.api.WebClientConfig;

import dev.langchain4j.mcp.client.DefaultMcpClient;

final class McpClientSupport {

    private McpClientSupport() {
    }

    static DefaultMcpClient.Builder clientBuilder(McpClientConfig config) {
        var builder = new DefaultMcpClient.Builder().autoHealthCheck(config.autoHealthCheck());
        config.key().ifPresent(builder::key);
        config.clientVersion().ifPresent(builder::clientVersion);
        config.clientName().ifPresent(builder::clientName);
        config.protocolVersion().ifPresent(builder::protocolVersion);
        config.toolExecutionTimeoutErrorMessage().ifPresent(builder::toolExecutionTimeoutErrorMessage);
        config.initializationTimeout().ifPresent(builder::initializationTimeout);
        config.toolExecutionTimeout().ifPresent(builder::toolExecutionTimeout);
        config.pingTimeout().ifPresent(builder::pingTimeout);
        config.promptsTimeout().ifPresent(builder::promptsTimeout);
        config.reconnectInterval().ifPresent(builder::reconnectInterval);
        config.resourcesTimeout().ifPresent(builder::resourcesTimeout);
        return builder;
    }

    static WebClientConfig defaultWebClientConfig() {
        return createWebClientConfig(Config.empty());
    }

    @Prototype.ConfigFactoryMethod("webClientConfig")
    static WebClientConfig createWebClientConfig(Config config) {
        var builder = WebClientConfig.builder()
                .followRedirects(false)
                .config(config);
        if (builder.connectTimeout().isEmpty() && !config.get("socket-options.connect-timeout").exists()) {
            builder.connectTimeout(Duration.ofSeconds(60));
        }
        return builder.buildPrototype();
    }

    static final class McpClientDecorator implements Prototype.BuilderDecorator<McpClientConfig.BuilderBase<?, ?>> {

        @Override
        public void decorate(McpClientConfig.BuilderBase<?, ?> target) {
            /*
            Backward compatibility for deprecated methods.
             */
            if (target.uri().isPresent() && target.sseUri().isEmpty()) {
                target.sseUri(target.uri().get());
            }
            if (target.uri().isEmpty() && target.sseUri().isPresent()) {
                target.uri(target.sseUri().get());
            }
        }
    }
}
