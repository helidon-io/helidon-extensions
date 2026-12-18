/*
 * Copyright (c) 2025, 2026 Oracle and/or its affiliates.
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

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.tls.Tls;
import io.helidon.webclient.api.WebClientConfig;

/**
 * Configuration for LangChain4j MCP (Model Context Protocol) clients.
 * LangChain4j supplies the defaults for omitted client name, version, timeouts, reconnect interval,
 * tool timeout message and logging options.
 */
@Prototype.Configured
@Prototype.Blueprint(decorator = McpClientSupport.McpClientDecorator.class)
@Prototype.CustomMethods(McpClientSupport.class)
interface McpClientConfigBlueprint {

    /**
     * The initial URI where to connect to the server and request an SSE
     * channel.
     *
     * @return sse uri
     */
    @Option.Configured
    @Option.Deprecated("uri")
    @Option.Redundant
    @Option.Required
    @Deprecated(forRemoval = true, since = "4.4.0")
    URI sseUri();

    /**
     * The URL of the MCP server.
     *
     * @return mcp server uri
     */
    @Option.Required
    @Option.Configured
    URI uri();

    /**
     * TLS configuration for the MCP server connection. When enabled, this overrides
     * the TLS configuration in {@link #webClientConfig()}.
     *
     * @return tls configuration
     */
    @Option.Configured
    Optional<Tls> tls();

    /**
     * Native WebClient configuration, including services for security, context propagation,
     * and tracing. The factory owns the WebClient created from this configuration.
     * Redirects are disabled by default. The client uses {@code web-client.connect-timeout} when set,
     * otherwise {@code web-client.socket-options.connect-timeout}, falling back to 60 seconds.
     * The WebClient read timeout defaults to 30 seconds in Helidon 27.0.2. Set {@code web-client.read-timeout}
     * to a longer positive duration for streams with longer pauses between reads.
     *
     * @return configuration of the MCP HTTP client
     */
    @Option.Configured("web-client")
    @Option.DefaultCode("McpClientSupport.defaultWebClientConfig()")
    WebClientConfig webClientConfig();

    /**
     * Sets the name that the client will use to identify itself to the
     * MCP server in the initialization message.
     *
     * @return client name
     */
    @Option.Configured
    Optional<String> clientName();

    /**
     * Sets the version string that the client will use to identify
     * itself to the MCP server in the initialization message.
     *
     * @return client version
     */
    @Option.Configured
    Optional<String> clientVersion();

    /**
     * Sets a unique identifier for the client. For a client created from configuration,
     * the configuration entry name is used when no key is specified. Otherwise, LangChain4j
     * generates a UUID when the key is absent. This key identifies the client in the service registry.
     *
     * @return client key
     */
    @Option.Configured
    Optional<String> key();

    /**
     * Sets the protocol version that the client will advertise in the
     * initialization message. When absent, LangChain4j detects the server protocol version.
     *
     * @return protocol version
     */
    @Option.Configured
    Optional<String> protocolVersion();

    /**
     * Sets the timeout for initializing the client.
     *
     * @return initialization timeout
     */
    @Option.Configured
    Optional<Duration> initializationTimeout();

    /**
     * Sets the timeout for tool execution.
     * This value applies to each tool execution individually.
     * A value of zero seconds means no timeout.
     *
     * @return tool execution timeout
     */
    @Option.Configured
    Optional<Duration> toolExecutionTimeout();

    /**
     * Sets the timeout for resource-related operations (listing resources as well as reading the contents of a resource).
     * A value of zero seconds means no timeout.
     *
     * @return resources timeout
     */
    @Option.Configured
    Optional<Duration> resourcesTimeout();

    /**
     * The timeout for prompt-related operations (listing prompts as well as rendering the contents of a prompt).
     * A value of zero seconds means no timeout.
     *
     * @return prompts timeout
     */
    @Option.Configured
    Optional<Duration> promptsTimeout();

    /**
     * The timeout to apply when waiting for a ping response.
     *
     * @return ping timeout
     */
    @Option.Configured
    Optional<Duration> pingTimeout();

    /**
     * The delay before attempting to reconnect after a failed connection.
     *
     * @return reconnect interval
     */
    @Option.Configured
    Optional<Duration> reconnectInterval();

    /**
     * Whether to run automatic health checks. Defaults to {@code true}.
     *
     * @return automatic health check setting
     */
    @Option.Configured
    @Option.DefaultBoolean(true)
    boolean autoHealthCheck();

    /**
     * The error message to return when a tool execution times out.
     *
     * @return time out error message
     */
    @Option.Configured
    Optional<String> toolExecutionTimeoutErrorMessage();

    /**
     * Whether to log request traffic.
     *
     * @return log request traffic
     */
    @Option.Configured
    Optional<Boolean> logRequests();

    /**
     * Whether to log response traffic.
     *
     * @return log response traffic
     */
    @Option.Configured
    Optional<Boolean> logResponses();

}
