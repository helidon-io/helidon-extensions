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

import io.helidon.common.features.api.Features;
import io.helidon.common.features.api.HelidonFlavor;

/**
 * Standalone Oracle AQ connector for Helidon Messaging.
 */
@Features.Name("AQ")
@Features.Description("Oracle AQ connector for Helidon Messaging")
@Features.Flavor(HelidonFlavor.SE)
@Features.Path({"Messaging", "Connectors", "AQ"})
@Features.Incubating
module io.helidon.extensions.messaging.connectors.aq {
    requires transitive io.helidon.builder.api;
    requires transitive io.helidon.common;
    requires transitive io.helidon.config;
    requires transitive io.helidon.faulttolerance;
    requires transitive io.helidon.messaging;
    requires transitive jakarta.jms.api;
    requires transitive java.sql;

    requires io.helidon.service.registry;
    requires java.naming;
    requires java.transaction;
    requires aqapi;
    requires com.oracle.database.jdbc;
    requires xdb;
    requires com.oracle.database.xml.xmlparserv2_sans_jaxp_services;

    requires static io.helidon.common.features.api;
    requires static io.helidon.config.metadata;

    exports io.helidon.extensions.messaging.connectors.aq;
}
