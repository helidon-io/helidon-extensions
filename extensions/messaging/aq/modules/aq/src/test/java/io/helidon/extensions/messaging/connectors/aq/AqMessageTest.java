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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Spliterator;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import io.helidon.messaging.MessageHeaderValue;

import org.junit.jupiter.api.Test;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class AqMessageTest {
    @Test
    void outgoingFactoriesRetainPrototypeAndSnapshotPayload() {
        byte[] bytes = {1, 2};
        AqMessageConfig<byte[]> config = AqMessageConfig.<byte[]>builder().entity(bytes)
                .correlationId("order-1").putProperty("attempt", (short) 2)
                .localMetadata("local", "private").buildPrototype();

        AqOutgoingMessage<byte[]> direct = AqOutgoingMessage.create(config);
        AqOutgoingMessage<byte[]> fromPrototype = config.build();
        assertThat(direct.prototype(), sameInstance(config));
        assertThat(fromPrototype.prototype(), sameInstance(config));
        config.entity()[0] = 9;
        direct.entity()[1] = 8;

        AqMessage<byte[]> common = direct;
        assertThat(common.entity(), is(new byte[]{1, 2}));
        assertThat(fromPrototype.entity(), is(new byte[]{1, 2}));
        assertThat(common.bodyAvailable(), is(true));
        assertThat(common.correlationId().orElseThrow(), is("order-1"));
        assertThat(common.headerValue("attempt").orElseThrow(), is(MessageHeaderValue.IntegerValue.create(2)));
        assertThat(common.localMetadata().text("local").orElseThrow(), is("private"));
        assertThat(common.messageId().isEmpty(), is(true));
        assertThat(common.timestamp().isEmpty(), is(true));
        assertThrows(NullPointerException.class, () -> AqOutgoingMessage.create((AqMessageConfig<String>) null));
        assertThrows(NullPointerException.class,
                     () -> AqOutgoingMessage.create((Consumer<AqMessageConfig.Builder<String>>) null));
    }

    @Test
    void reusingBuilderPreservesOutgoingMetadata() {
        var recipient = AqRecipient.builder().name("DELIVERY").build();
        var recipients = new ArrayList<>(List.of(recipient));
        var builder = AqMessage.builder("body").recipients(recipients)
                .correlationId("order-1").type("order").replyTo("REPLIES").replyToType(AqDestinationType.TOPIC);
        var first = builder.build();
        recipients.clear();
        var second = builder.recipients(recipients).correlationId("order-2").type("update")
                .replyTo("OTHER").replyToType(AqDestinationType.QUEUE).build();

        assertThat(first.recipients(), is(List.of(recipient)));
        assertThat(first.correlationId().orElseThrow(), is("order-1"));
        assertThat(first.type().orElseThrow(), is("order"));
        assertThat(first.replyTo().orElseThrow(), is("REPLIES"));
        assertThat(first.replyToType(), is(AqDestinationType.TOPIC));
        assertThat(second.recipients().isEmpty(), is(true));
        assertThrows(IllegalArgumentException.class, () -> builder.replyToAgent(recipient).build());
    }

    @Test
    void dedicatedMapFactoriesSnapshotArbitraryMapImplementations() {
        class ApplicationMap extends LinkedHashMap<String, byte[]> {
            private static final long serialVersionUID = 1L;
        }

        List<Map<String, byte[]>> inputs = List.of(new ApplicationMap(),
                                                   new TreeMap<>(Comparator.reverseOrder()),
                                                   new IdentityHashMap<>(),
                                                   new ConcurrentHashMap<>());
        for (var input : inputs) {
            byte[] bytes = {1, 2};
            input.put("middle", bytes);
            input.put("first", new byte[]{3});
            input.put("last", new byte[]{4});
            List<String> order = List.copyOf(input.keySet());

            AqMessageConfig.Builder<Map<String, byte[]>> builder = AqMessage.builder(input);
            AqMessage<Map<String, byte[]>> built = builder.build();
            AqMessage<Map<String, byte[]>> created = AqMessage.create(input);
            input.clear();
            bytes[0] = 9;

            for (var message : List.of(built, created)) {
                Map<String, byte[]> read = message.entity();
                assertThat(List.copyOf(read.keySet()), is(order));
                assertThat(read.get("middle"), is(new byte[]{1, 2}));
                read.get("middle")[1] = 8;
                assertThat(message.entity().get("middle"), is(new byte[]{1, 2}));
            }
        }
    }

    @Test
    void dedicatedMapPrototypeCreatesMessages() {
        byte[] bytes = {1, 2};
        var source = new LinkedHashMap<>(Map.of("binary", bytes));
        var prototype = AqMessage.builder(source).correlationId("order-1").buildPrototype();
        var created = AqOutgoingMessage.create(prototype);
        var built = prototype.build();
        var rebuilt = AqMessageConfig.builder(prototype).build();
        bytes[0] = 9;
        source.put("later", new byte[]{3});

        for (var message : List.of(created, built)) {
            assertThat(message.prototype(), sameInstance(prototype));
            assertThat(message.correlationId().orElseThrow(), is("order-1"));
            assertThat(message.entity().get("binary"), is(new byte[]{1, 2}));
            assertThat(message.entity().containsKey("later"), is(false));
        }
        assertThat(rebuilt.entity().get("binary"), is(new byte[]{1, 2}));
        var later = prototype.build().entity();
        assertThat(later.get("binary"), is(new byte[]{9, 2}));
        assertThat(later.get("later"), is(new byte[]{3}));
    }

    @Test
    void copyingMetadataOntoMapBuilderPreservesItsPayloadContract() {
        var metadata = AqMessageConfig.<Map<String, String>>builder().correlationId("order-1");
        var built = AqMessage.builder(Map.of("order", "123")).from(metadata).build();
        assertThat(built.entity(), is(Map.of("order", "123")));
        assertThat(built.correlationId().orElseThrow(), is("order-1"));
    }

    @Test
    void dedicatedMapFactoriesRejectEqualKeysEvenWhenPreviousValueIsNull() {
        List<String> first = new ArrayList<>(List.of("key"));
        List<String> second = new ArrayList<>(first);
        var identity = new IdentityHashMap<List<String>, String>();
        var sorted = new TreeMap<List<String>, String>(Comparator.comparingInt(key -> key == first ? 0 : 1));
        for (var input : List.<Map<List<String>, String>>of(identity, sorted)) {
            input.put(first, null);
            input.put(second, null);
            assertThat(input.size(), is(2));
            assertThrows(IllegalArgumentException.class, () -> AqMessage.create(input));
            assertThrows(IllegalArgumentException.class, () -> AqMessage.builder(input).build());
        }
    }

    @Test
    void genericConstructionRejectsIncompatibleMapSnapshots() {
        var concrete = new LinkedHashMap<String, String>();
        concrete.put("key", "value");
        assertThrows(IllegalArgumentException.class,
                     () -> AqOutgoingMessage.<LinkedHashMap<String, String>>builder().entity(concrete).build());

        List<Map<String, String>> inputs = List.of(concrete, Map.of("key", "value"), new TreeMap<>(concrete));
        for (var input : inputs) {
            assertThrows(IllegalArgumentException.class,
                         () -> AqMessage.<Map<String, String>>builder().entity(input).build());
            assertThrows(IllegalArgumentException.class,
                         () -> AqOutgoingMessage.<Map<String, String>>create(builder -> builder.entity(input)));
            assertThrows(IllegalArgumentException.class,
                         () -> AqOutgoingMessage.create(AqMessageConfig.<Map<String, String>>builder()
                                                                    .entity(input).buildPrototype()));
            assertThrows(IllegalArgumentException.class,
                         () -> AqMessageConfig.<Map<String, String>>builder().entity(input).buildPrototype().build());
        }
        Map<String, String> compatible = Collections.unmodifiableMap(concrete);
        var built = AqOutgoingMessage.<Map<String, String>>builder().entity(compatible).build();
        concrete.clear();
        assertThat(built.entity(), is(Map.of("key", "value")));
    }

    @Test
    void replacingDedicatedFactoryEntityWithRawMapFailsAtBuild() {
        var builder = AqMessage.builder(Map.of("order", "123"));
        var replacement = new ConcurrentHashMap<>(Map.of("order", "456"));
        builder.entity(replacement);
        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    void mapSnapshotRoundTripsWithOrderedViews() throws IOException, ClassNotFoundException {
        var source = new LinkedHashMap<String, Integer>();
        source.put("z", 2);
        source.put("a", 1);
        var prototype = AqMessage.builder(source).buildPrototype();
        var snapshot = prototype.build().entity();
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(snapshot);
        }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            var restored = (Map<?, ?>) input.readObject();
            for (Map<?, ?> view : List.of(prototype.entity(), snapshot, restored)) {
                for (var entries : List.of(view.keySet(), view.values(), view.entrySet())) {
                    assertThat(entries.spliterator().hasCharacteristics(Spliterator.ORDERED), is(true));
                }
                assertThat(view.keySet().stream().toList(), is(List.of("z", "a")));
                assertThat(view.values().stream().toList(), is(List.of(2, 1)));
                assertThat(view.entrySet().stream().toList(), is(List.of(Map.entry("z", 2), Map.entry("a", 1))));
            }
        }
    }

    @Test
    void mapPrototypeAndSnapshotRejectComputeCallbacksBeforeInvokingThem() {
        var prototype = AqMessage.builder(Map.of("order", "123")).buildPrototype();
        for (var map : List.of(prototype.entity(), prototype.build().entity())) {
            assertThrows(UnsupportedOperationException.class,
                         () -> map.compute("order", (key, value) -> fail("compute invoked its callback")));
            assertThrows(UnsupportedOperationException.class,
                         () -> map.computeIfPresent("order", (key, value) -> fail("computeIfPresent invoked its callback")));
            assertThrows(UnsupportedOperationException.class,
                         () -> map.computeIfAbsent("missing", key -> fail("computeIfAbsent invoked its callback")));
        }
    }

    @Test
    void snapshotsBinaryBodiesAndTypedProperties() {
        byte[] bytes = {1, 2};
        AqOutgoingMessage<byte[]> message = AqMessage.builder(bytes)
                .correlationId("order-1")
                .putProperty("attempt", (short) 2)
                .putProperty("confirmed", true)
                .addRecipient(AqRecipient.builder().name("DELIVERY").build())
                .build();
        bytes[0] = 9;
        message.entity()[1] = 8;

        assertThat(message.entity(), is(new byte[]{1, 2}));
        assertThat(message.properties().get("attempt"), is((short) 2));
        assertThat(message.headerValue("attempt").orElseThrow(), is(MessageHeaderValue.IntegerValue.create(2)));
        assertThat(message.headerValue("confirmed").orElseThrow(), is(MessageHeaderValue.BooleanValue.create(true)));
        assertThat(message.recipients().getFirst().name().orElseThrow(), is("DELIVERY"));
    }

    @Test
    void snapshotsMapValuesAndBufferPositions() {
        byte[] bytes = {1, 2};
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("binary", bytes);
        map.put("empty", null);
        AqMessage<Map<String, Object>> message = AqMessage.builder(map).build();
        bytes[0] = 4;
        map.put("later", true);
        ((byte[]) message.entity().get("binary"))[1] = 5;

        assertThat(((byte[]) message.entity().get("binary")), is(new byte[]{1, 2}));
        assertThat(message.entity().containsKey("empty"), is(true));
        assertThat(message.entity().containsKey("later"), is(false));
        assertThrows(UnsupportedOperationException.class, () -> message.entity().put("new", 1));

        ByteBuffer buffer = ByteBuffer.wrap(new byte[]{0, 1, 2});
        buffer.position(1);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        AqMessage<ByteBuffer> binary = AqMessage.builder(buffer).build();
        buffer.put(1, (byte) 9);
        binary.entity().get();
        assertThat(binary.entity().remaining(), is(2));
        assertThat(binary.entity().order(), is(ByteOrder.LITTLE_ENDIAN));
        assertThat(binary.entity().get(), is((byte) 1));
    }

    @Test
    void snapshotsSqlAttributesAndNulls() {
        byte[] bytes = {1, 2};
        Timestamp timestamp = Timestamp.valueOf("2026-10-15 10:15:30.123456789");
        AqAdt adt = AqAdt.create("APP.ORDER_TYPE", List.of(bytes, timestamp, AqAdt.NullValue.INSTANCE));
        bytes[0] = 8;
        timestamp.setNanos(0);
        ((byte[]) adt.attributes().getFirst())[1] = 9;
        ((Timestamp) adt.attributes().get(1)).setNanos(0);

        assertThat((byte[]) adt.attributes().getFirst(), is(new byte[]{1, 2}));
        assertThat(((Timestamp) adt.attributes().get(1)).getNanos(), is(123456789));
        assertThat(adt.attributes().get(2), is(AqAdt.NullValue.INSTANCE));
        assertThrows(IllegalArgumentException.class,
                     () -> AqAdt.create("APP.TYPE", List.of(new Object())));
    }

    @Test
    void sqlValueFactoriesPreserveShapesAndSnapshotLists() {
        List<Object> values = new ArrayList<>(List.of("first", AqAdt.NullValue.INSTANCE));
        AqAdt object = AqAdt.create("APP.OBJECT_TYPE", values);
        AqAdt array = AqAdt.createArray("APP.ARRAY_TYPE", values);
        values.clear();

        assertThat(object.kind(), is(AqAdt.Kind.STRUCT));
        assertThat(array.kind(), is(AqAdt.Kind.ARRAY));
        assertThat(object.typeName(), is("APP.OBJECT_TYPE"));
        assertThat(array.typeName(), is("APP.ARRAY_TYPE"));
        assertThat(object.attributes(), is(List.of("first", AqAdt.NullValue.INSTANCE)));
        assertThat(array.attributes(), is(object.attributes()));
        assertThrows(UnsupportedOperationException.class, () -> array.attributes().clear());
        assertThat(AqAdt.createArray("APP.EMPTY_ARRAY", List.of()).attributes(), is(List.of()));
    }

    @Test
    void sqlValueFactoriesRejectInvalidInputs() {
        assertThrows(NullPointerException.class, () -> AqAdt.create(null, List.of()));
        assertThrows(NullPointerException.class, () -> AqAdt.createArray(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> AqAdt.create(" ", List.of()));
        assertThrows(IllegalArgumentException.class, () -> AqAdt.createArray("", List.of()));
        assertThrows(NullPointerException.class, () -> AqAdt.create("APP.OBJECT_TYPE", null));
        assertThrows(NullPointerException.class, () -> AqAdt.createArray("APP.ARRAY_TYPE", null));
        assertThrows(NullPointerException.class, () -> AqAdt.create("APP.OBJECT_TYPE", Collections.singletonList(null)));
        assertThrows(NullPointerException.class, () -> AqAdt.createArray("APP.ARRAY_TYPE", Collections.singletonList(null)));
    }

    @Test
    void concreteMapFactoriesNormalizeEntityType() {
        HashMap<String, Object> entity = new HashMap<>();
        entity.put("one", 1);
        AqMessage<Map<String, Object>> message = AqMessage.create(entity);
        var builder = AqMessage.builder(entity);
        AqMessageConfig.Builder<Map<String, Object>> typedBuilder = builder;
        var built = typedBuilder.build();
        entity.clear();
        assertThat(message.entity(), is(Map.of("one", 1)));
        assertThat(built.entity(), is(Map.of("one", 1)));
        assertThrows(IllegalArgumentException.class, () -> AqMessage.<HashMap<String, Object>>create(entity));
        assertThrows(UnsupportedOperationException.class, () -> built.entity().put("two", 2));
        assertThrows(IllegalArgumentException.class, () -> AqMessage.<HashMap<String, Object>>builder(entity));
        Object erased = entity;
        assertThrows(IllegalArgumentException.class, () -> AqMessage.builder(erased));
        assertThrows(NullPointerException.class, () -> AqMessage.builder((Map<String, Object>) null));
    }

    @Test
    void validatesRecipientsWithoutRequiringALocalConsumerName() {
        assertThrows(IllegalArgumentException.class, () -> AqRecipient.builder().build());
        assertThrows(IllegalArgumentException.class, () -> AqRecipient.builder().name(" ").build());
        assertThrows(IllegalArgumentException.class, () -> AqRecipient.builder().name("consumer").protocol(-1).build());
        AqRecipient remote = AqRecipient.builder().address("APP.EVENTS@REMOTE").build();
        assertThat(remote.name().isEmpty(), is(true));
        assertThat(remote.address().orElseThrow(), is("APP.EVENTS@REMOTE"));
    }

    @Test
    void rejectsNonportableProperties() {
        assertThrows(IllegalArgumentException.class,
                     () -> AqMessage.builder("body").putProperty("bad-name", "value").build());
        assertThrows(IllegalArgumentException.class,
                     () -> AqMessage.builder("body").putProperty("AND", true).build());
        assertThrows(IllegalArgumentException.class,
                     () -> AqMessage.builder("body").putProperty("JMSXGroupSeq", "2").build());
        assertThrows(IllegalArgumentException.class,
                     () -> AqMessage.builder("body").putProperty("property", new byte[]{1}).build());
    }
}
