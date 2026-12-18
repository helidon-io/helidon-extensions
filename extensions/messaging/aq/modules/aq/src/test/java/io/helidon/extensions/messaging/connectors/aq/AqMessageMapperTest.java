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

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serial;
import java.io.Serializable;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.Struct;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.jms.BytesMessage;
import javax.jms.JMSException;
import javax.jms.MapMessage;
import javax.jms.ObjectMessage;
import javax.jms.Queue;
import javax.jms.Session;
import javax.jms.TextMessage;

import io.helidon.messaging.DeadLetterMessage;
import io.helidon.messaging.Message;
import io.helidon.messaging.MessageHeaderValue;
import io.helidon.messaging.MessagingException;

import oracle.jdbc.OracleData;
import oracle.jdbc.OracleDataFactory;
import oracle.jms.AQjmsAdtMessage;
import oracle.jms.AQjmsAgent;
import oracle.jms.AQjmsDestination;
import oracle.jms.AQjmsObjectMessage;
import oracle.jms.AQjmsSession;
import oracle.jms.AdtMessage;
import oracle.xdb.XMLType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AqMessageMapperTest {
    @Test
    void incomingAndOutgoingExposeTheSameMessageMetadataContract() throws Exception {
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getText()).thenReturn("body");
        when(incoming.getJMSMessageID()).thenReturn("ID:received");
        when(incoming.getJMSCorrelationID()).thenReturn("order-1");
        when(incoming.getJMSType()).thenReturn("order");
        when(incoming.getJMSTimestamp()).thenReturn(42L);
        when(incoming.getPropertyNames()).thenReturn(Collections.enumeration(List.of("count")));
        when(incoming.getObjectProperty("count")).thenReturn((short) 2);
        AqMessage<?> received = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, false));
        AqMessage<String> outgoing = AqMessage.builder("body").correlationId("order-1")
                .type("order").putProperty("count", (short) 2).build();

        assertThat(received.entity(), is(outgoing.entity()));
        assertThat(received.bodyAvailable(), is(outgoing.bodyAvailable()));
        assertThat(received.correlationId(), is(outgoing.correlationId()));
        assertThat(received.type(), is(outgoing.type()));
        assertThat(received.properties(), is(outgoing.properties()));
        assertThat(received.headerValue("count"), is(outgoing.headerValue("count")));
        assertThat(received.messageId().orElseThrow(), is("ID:received"));
        assertThat(received.timestamp().orElseThrow(), is(42L));
        assertThat(outgoing.messageId().isEmpty(), is(true));
        assertThat(outgoing.timestamp().isEmpty(), is(true));
    }

    @Test
    void unavailableIncomingBodyForwardsOnlyToJmsWithItsMetadata() throws Exception {
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getJMSMessageID()).thenReturn("ID:rejected");
        when(incoming.getJMSCorrelationID()).thenReturn("order-1");
        when(incoming.getPropertyNames()).thenReturn(Collections.enumeration(List.of("count")));
        when(incoming.getObjectProperty("count")).thenReturn((short) 2);
        AqMessage<?> rejected = AqMessageMapper.metadataOnly(incoming);
        assertThat(rejected.bodyAvailable(), is(false));
        assertThat(rejected.messageId().orElseThrow(), is("ID:rejected"));
        assertThrows(MessagingException.class, rejected::entity);

        Session session = mock(Session.class);
        javax.jms.Message forwarded = mock(javax.jms.Message.class);
        when(session.createMessage()).thenReturn(forwarded);
        assertThat(AqMessageMapper.toNative(session, rejected, config(AqPayloadType.JMS, false)), sameInstance(forwarded));
        verify(forwarded).setJMSCorrelationID("order-1");
        verify(forwarded).setObjectProperty("count", (short) 2);
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(session, rejected, config(AqPayloadType.ADT, false)));
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(session, rejected, config(AqPayloadType.XML, false)));
    }

    @Test
    void mapsTextHeadersAndReplyTo() throws Exception {
        Session session = mock(Session.class);
        TextMessage nativeMessage = mock(TextMessage.class);
        Queue replyTo = mock(Queue.class);
        when(session.createTextMessage("body")).thenReturn(nativeMessage);
        when(session.createQueue("APP.REPLIES")).thenReturn(replyTo);
        AqMessage<String> message = AqMessage.builder("body")
                .correlationId("order-1")
                .type("order")
                .replyTo("APP.REPLIES")
                .putProperty("count", (short) 2)
                .putProperty("JMSXGroupID", "orders")
                .putProperty("JMSXGroupSeq", 3)
                .build();

        assertThat(AqMessageMapper.toNative(session, message, config(AqPayloadType.JMS, false)), sameInstance(nativeMessage));
        verify(nativeMessage).setJMSCorrelationID("order-1");
        verify(nativeMessage).setJMSType("order");
        verify(nativeMessage).setJMSReplyTo(replyTo);
        verify(nativeMessage).setObjectProperty("count", (short) 2);
        verify(nativeMessage).setStringProperty("JMSXGroupID", "orders");
        verify(nativeMessage).setIntProperty("JMSXGroupSeq", 3);
    }

    @Test
    void rejectsUnsupportedOrDuplicatePortableHeaders() {
        Session session = mock(Session.class);
        Message<String> duplicate = Message.builder("body")
                .addHeader("same", "one").addHeader("same", "two").build();
        Message<String> unsupported = Message.builder("body")
                .addHeader("binary", MessageHeaderValue.BinaryValue.create(new byte[]{1})).build();
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(session, duplicate, config(AqPayloadType.JMS, false)));
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(session, unsupported, config(AqPayloadType.JMS, false)));
    }

    @Test
    void readsCompleteBinaryPayloadAndRetainsMetadataOnFailure() throws Exception {
        BytesMessage nativeMessage = mock(BytesMessage.class);
        when(nativeMessage.getBodyLength()).thenReturn(3L);
        when(nativeMessage.getJMSMessageID()).thenReturn("ID:one");
        when(nativeMessage.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AtomicInteger offset = new AtomicInteger();
        doAnswer(invocation -> {
            byte[] chunk = invocation.getArgument(0);
            int index = offset.getAndIncrement();
            chunk[0] = (byte) (index + 1);
            return 1;
        }).when(nativeMessage).readBytes(any(byte[].class), anyInt());
        AqMessage<?> message = AqMessageMapper.fromNative(nativeMessage, config(AqPayloadType.JMS, false));
        ((byte[]) message.entity())[0] = 9;
        assertThat((byte[]) message.entity(), is(new byte[]{1, 2, 3}));

        when(nativeMessage.getBodyLength()).thenReturn(1_048_577L);
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.fromNative(nativeMessage, config(AqPayloadType.JMS, false)));
        AqMessage<?> rejected = AqMessageMapper.metadataOnly(nativeMessage);
        assertThat(rejected.messageId().orElseThrow(), is("ID:one"));
        assertThat(rejected.bodyAvailable(), is(false));
        assertThrows(MessagingException.class, rejected::entity);
    }

    @Test
    void rejectsTruncatedBinaryPayload() throws Exception {
        BytesMessage nativeMessage = mock(BytesMessage.class);
        when(nativeMessage.getBodyLength()).thenReturn(3L);
        when(nativeMessage.readBytes(any(byte[].class), anyInt())).thenReturn(0);
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.fromNative(nativeMessage, config(AqPayloadType.JMS, false)));
    }

    @Test
    void jmsWritesCannotModifyGenericOrAqMessageBytes() throws Exception {
        byte[] source = {1, 2};
        for (Message<byte[]> message : List.of(Message.create(source), AqMessage.create(source))) {
            Session session = mock(Session.class);
            BytesMessage outgoing = mock(BytesMessage.class);
            when(session.createBytesMessage()).thenReturn(outgoing);
            AqMessageMapper.toNative(session, message, config(AqPayloadType.JMS, false));

            var written = ArgumentCaptor.forClass(byte[].class);
            verify(outgoing).writeBytes(written.capture());
            assertThat(written.getValue(), is(new byte[]{1, 2}));
            written.getValue()[0] = 9;
            assertThat(message.entity(), is(new byte[]{1, 2}));
            assertThat(source, is(new byte[]{1, 2}));
        }
    }

    @Test
    void mapsOutboundBufferWithoutChangingPosition() throws Exception {
        Session session = mock(Session.class);
        BytesMessage nativeMessage = mock(BytesMessage.class);
        when(session.createBytesMessage()).thenReturn(nativeMessage);
        ByteBuffer buffer = ByteBuffer.wrap(new byte[]{0, 1, 2});
        buffer.position(1);

        AqMessageMapper.toNative(session, Message.create(buffer), config(AqPayloadType.JMS, false));
        verify(nativeMessage).writeBytes(new byte[]{1, 2});
        assertThat(buffer.position(), is(1));
    }

    @Test
    void snapshotsMapPayload() throws Exception {
        byte[] bytes = {1, 2};
        MapMessage nativeMessage = mock(MapMessage.class);
        when(nativeMessage.getMapNames()).thenReturn(Collections.enumeration(List.of("binary")));
        when(nativeMessage.getObject("binary")).thenReturn(bytes);
        when(nativeMessage.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AqMessage<?> message = AqMessageMapper.fromNative(nativeMessage, config(AqPayloadType.JMS, false));
        bytes[0] = 9;
        assertThat((byte[]) ((Map<?, ?>) message.entity()).get("binary"), is(new byte[]{1, 2}));
    }

    @Test
    void disabledObjectMappingDoesNotReadOrSerializePayload() throws Exception {
        ObjectMessage incoming = mock(ObjectMessage.class);
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, false)));
        verify(incoming, never()).getObject();

        TrackedObject.SERIALIZATIONS.set(0);
        AqMessage<TrackedObject> message = AqMessage.create(new TrackedObject());
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(mock(Session.class), message, config(AqPayloadType.JMS, false)));
        assertThat(TrackedObject.SERIALIZATIONS.get(), is(0));
    }

    @Test
    void childLoadedObjectReachesJmsWithItsOriginalClass() throws Exception {
        URL testClasses = ApplicationDto.class.getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new URLClassLoader(new URL[] {testClasses}, ClassLoader.getPlatformClassLoader())) {
            Class<?> dtoType = loader.loadClass(ApplicationDto.class.getName());
            Serializable dto = (Serializable) dtoType.getConstructor(String.class).newInstance("order");
            Session session = mock(Session.class);
            when(session.createObjectMessage(any(Serializable.class))).thenReturn(new AQjmsObjectMessage());
            AqMessageMapper.toNative(session, Message.create(dto), config(AqPayloadType.JMS, true));
            verify(session).createObjectMessage(same(dto));

            ObjectMessage incoming = mock(ObjectMessage.class);
            when(incoming.getObject()).thenReturn(new ArrayList<>(List.of(dto)));
            when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
            AqMessage<?> snapshot = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, true));
            Object restored = ((List<?>) snapshot.entity()).getFirst();
            assertThat(restored.getClass() == dtoType, is(true));
        }
    }

    @Test
    void outgoingObjectIsSnapshottedWithoutRunningDeserializationHooks() throws Exception {
        Session session = mock(Session.class);
        when(session.createObjectMessage(any(Serializable.class))).thenAnswer(invocation -> {
            ObjectMessage nativeMessage = new AQjmsObjectMessage();
            nativeMessage.setObject(invocation.getArgument(0));
            return nativeMessage;
        });
        var payload = new TrackedObject();
        payload.quantity = 3;
        TrackedObject.DESERIALIZATIONS.set(0);
        var mapped = (ObjectMessage) AqMessageMapper.toNative(session, Message.create(payload), config(AqPayloadType.JMS, true));
        payload.quantity = 7;
        assertThat(TrackedObject.DESERIALIZATIONS.get(), is(0));
        assertThat(((TrackedObject) mapped.getObject()).quantity, is(3));
        assertThat(TrackedObject.DESERIALIZATIONS.get(), is(1));
    }

    @Test
    void disabledForwardDoesNotDeserializeIncomingObjectSnapshot() throws Exception {
        TrackedObject.DESERIALIZATIONS.set(0);
        ObjectMessage incoming = mock(ObjectMessage.class);
        when(incoming.getObject()).thenReturn(new TrackedObject());
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AqMessage<?> snapshot = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, true));

        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.toNative(mock(Session.class), snapshot, config(AqPayloadType.JMS, false)));
        assertThat(TrackedObject.DESERIALIZATIONS.get(), is(0));
    }

    @Test
    void incomingObjectSnapshotIsIndependentOfProviderAndReaders() throws Exception {
        ArrayList<String> payload = new ArrayList<>(List.of("original"));
        ObjectMessage incoming = mock(ObjectMessage.class);
        when(incoming.getObject()).thenReturn(payload);
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AqMessage<?> snapshot = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, true));
        payload.clear();
        ((List<?>) snapshot.entity()).clear();
        assertThat(snapshot.entity(), is(List.of("original")));
    }

    @Test
    void objectMapsRetainObjectMessageRepresentation() throws Exception {
        ObjectMessage incoming = mock(ObjectMessage.class);
        when(incoming.getObject()).thenReturn((Serializable) Map.of("nested", List.of("value")));
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AqMessage<?> snapshot = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, true));
        assertThat(snapshot.entity(), is(Map.of("nested", List.of("value"))));

        Session session = mock(Session.class);
        when(session.createObjectMessage(any(Serializable.class))).thenReturn(mock(ObjectMessage.class));
        AqMessageMapper.toNative(session, snapshot, config(AqPayloadType.JMS, true));
        verify(session).createObjectMessage((Serializable) Map.of("nested", List.of("value")));
        verify(session, never()).createMapMessage();
    }

    @Test
    void unavailableMetadataStillProducesFailureEnvelope() throws Exception {
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getText()).thenReturn("body");
        when(incoming.getPropertyNames()).thenThrow(new JMSException("property decoding failed"));
        when(incoming.getJMSMessageID()).thenThrow(new JMSException("ID unavailable"));
        when(incoming.getJMSCorrelationID()).thenReturn("failed-order");
        when(incoming.getJMSTimestamp()).thenThrow(new JMSException("timestamp unavailable"));
        when(incoming.getJMSExpiration()).thenThrow(new JMSException("expiration unavailable"));
        when(incoming.getJMSPriority()).thenThrow(new JMSException("priority unavailable"));
        when(incoming.getJMSDeliveryMode()).thenThrow(new JMSException("delivery mode unavailable"));
        when(incoming.getJMSRedelivered()).thenThrow(new JMSException("redelivery flag unavailable"));
        assertThrows(MessagingException.class,
                     () -> AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, false)));
        AqMessage<?> rejected = AqMessageMapper.metadataOnly(incoming);
        assertThat(rejected.bodyAvailable(), is(false));
        assertThat(rejected.messageId().isEmpty(), is(true));
        assertThat(rejected.correlationId().orElseThrow(), is("failed-order"));
        assertThat(rejected.headers().entries().isEmpty(), is(true));
        assertThat(rejected.localMetadata().values().isEmpty(), is(true));
        assertThat(rejected.properties().isEmpty(), is(true));
        assertThat(rejected.timestamp().isEmpty(), is(true));
        assertThat(rejected.expiration().isEmpty(), is(true));
        assertThat(rejected.priority().isEmpty(), is(true));
        assertThat(rejected.deliveryMode().isEmpty(), is(true));
        assertThat(rejected.redelivered().isEmpty(), is(true));
        assertThat(rejected.attempts().isEmpty(), is(true));
        assertThat(rejected.sender().isEmpty(), is(true));
        assertThrows(MessagingException.class, rejected::entity);

        Session session = mock(Session.class);
        javax.jms.Message forwarded = mock(javax.jms.Message.class);
        when(session.createMessage()).thenReturn(forwarded);
        assertThat(AqMessageMapper.toNative(session, rejected, config(AqPayloadType.JMS, false)), sameInstance(forwarded));
        verify(session).createMessage();
    }

    @Test
    void failureEnvelopeRetainsReadableMetadata() throws Exception {
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getPropertyNames()).thenReturn(Collections.enumeration(
                List.of("attempt", "region", "trace-id", "confirmed")));
        when(incoming.getObjectProperty("attempt")).thenReturn((short) 2);
        when(incoming.getObjectProperty("region")).thenThrow(new JMSException("region unavailable"));
        when(incoming.getObjectProperty("trace-id")).thenReturn("order-42");
        when(incoming.getObjectProperty("confirmed")).thenReturn(false);
        when(incoming.getJMSMessageID()).thenReturn("ID:order-42");
        when(incoming.getJMSTimestamp()).thenThrow(new JMSException("timestamp unavailable"));
        when(incoming.getJMSExpiration()).thenReturn(0L);
        when(incoming.getJMSRedelivered()).thenReturn(false);

        AqMessage<?> rejected = AqMessageMapper.metadataOnly(incoming);

        assertThat(rejected.properties(), is(Map.of("attempt", (short) 2, "confirmed", false)));
        assertThat(rejected.headerValue("attempt").orElseThrow(), is(MessageHeaderValue.IntegerValue.create(2)));
        assertThat(rejected.headerValue("confirmed").orElseThrow(), is(MessageHeaderValue.BooleanValue.create(false)));
        assertThat(rejected.messageId().orElseThrow(), is("ID:order-42"));
        assertThat(rejected.timestamp().isEmpty(), is(true));
        assertThat(rejected.expiration().orElseThrow(), is(0L));
        assertThat(rejected.redelivered().orElseThrow(), is(false));
        assertThat(rejected.bodyAvailable(), is(false));
        assertThrows(MessagingException.class, rejected::entity);
    }

    @Test
    void failureEnvelopeOmitsIncompleteReplyToAndKeepsIndependentFields() throws Exception {
        AQjmsDestination destination = mock(AQjmsDestination.class);
        when(destination.getCompleteName()).thenReturn("APP.REPLIES");
        when(destination.getQueueName()).thenThrow(new IllegalStateException("unknown destination kind"));
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getPropertyNames()).thenThrow(new JMSException("unavailable names"));
        when(incoming.getObjectProperty("JMSXAppID")).thenReturn("orders");
        when(incoming.getJMSReplyTo()).thenReturn(destination);
        when(incoming.getJMSPriority()).thenReturn(4);

        AqMessage<?> rejected = AqMessageMapper.metadataOnly(incoming);

        assertThat(rejected.replyTo().isEmpty(), is(true));
        assertThat(rejected.replyToAgent().isEmpty(), is(true));
        assertThat(rejected.localMetadata().text(AqMessage.RECEIVED_APPLICATION_ID_METADATA).orElseThrow(), is("orders"));
        assertThat(rejected.priority().orElseThrow(), is(4));
    }

    @Test
    void snapshotsNativeReplyToAgents() throws Exception {
        AQjmsAgent agent = new AQjmsAgent("consumer", "APP.REPLIES@REMOTE", 0);
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getText()).thenReturn("body");
        when(incoming.getJMSReplyTo()).thenReturn(agent);
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        AqMessage<?> snapshot = AqMessageMapper.fromNative(incoming, config(AqPayloadType.JMS, false));
        agent.setAddress("MUTATED");
        assertThat(snapshot.replyTo().isEmpty(), is(true));
        assertThat(snapshot.replyToAgent().orElseThrow().address().orElseThrow(), is("APP.REPLIES@REMOTE"));

        Session session = mock(Session.class);
        TextMessage outgoing = mock(TextMessage.class);
        when(session.createTextMessage("body")).thenReturn(outgoing);
        AqMessageMapper.toNative(session, snapshot, config(AqPayloadType.JMS, false));
        ArgumentCaptor<AQjmsAgent> replyTo = ArgumentCaptor.forClass(AQjmsAgent.class);
        verify(outgoing).setJMSReplyTo(replyTo.capture());
        assertThat(replyTo.getValue().getName(), is("consumer"));
        assertThat(replyTo.getValue().getAddress(), is("APP.REPLIES@REMOTE"));
    }

    @Test
    void genericAdtFactoryDetachesAndRecreatesSqlValues() throws Exception {
        Struct struct = mock(Struct.class);
        byte[] bytes = {1, 2};
        when(struct.getSQLTypeName()).thenReturn("APP.ORDER_TYPE");
        when(struct.getAttributes(Map.of())).thenReturn(new Object[]{new BigDecimal("42"), bytes, null});
        OracleDataFactory factory = (OracleDataFactory) AqMessageMapper.payloadFactory(config(AqPayloadType.ADT, false));
        OracleData data = factory.create(struct, Types.STRUCT);
        bytes[0] = 9;
        AdtMessage incoming = mock(AdtMessage.class);
        when(incoming.getAdtPayload()).thenReturn(data);
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());

        AqMessage<?> message = AqMessageMapper.fromNative(incoming, config(AqPayloadType.ADT, false));
        AqAdt entity = (AqAdt) message.entity();
        assertThat(entity.typeName(), is("APP.ORDER_TYPE"));
        assertThat((byte[]) entity.attributes().get(1), is(new byte[]{1, 2}));
        assertThat(entity.attributes().get(2), is(AqAdt.NullValue.INSTANCE));
        verify(incoming, never()).getJMSType();
        verify(incoming, never()).getJMSReplyTo();

        AQjmsSession session = mock(AQjmsSession.class);
        AQjmsAdtMessage outgoing = mock(AQjmsAdtMessage.class);
        when(session.createORAMessage(any(OracleData.class))).thenReturn(outgoing);
        DeadLetterMessage<AqAdt> deadLetter = DeadLetterMessage.create(Message.create(entity), "orders", 1,
                                                                          new IllegalStateException("failed"));
        AqMessageMapper.toNative(session, deadLetter, config(AqPayloadType.ADT, false));
        ArgumentCaptor<OracleData> payload = ArgumentCaptor.forClass(OracleData.class);
        verify(session).createORAMessage(payload.capture());
        Connection connection = mock(Connection.class);
        payload.getValue().toJDBCObject(connection);
        verify(connection).createStruct(eq("APP.ORDER_TYPE"), any(Object[].class));
        ArgumentCaptor<Object[]> attributes = ArgumentCaptor.forClass(Object[].class);
        verify(connection).createStruct(eq("APP.ORDER_TYPE"), attributes.capture());
        assertThat(attributes.getValue()[0], is(new BigDecimal("42")));
        assertThat((byte[]) attributes.getValue()[1], is(new byte[]{1, 2}));
        assertThat(attributes.getValue()[2] == null, is(true));
        ((byte[]) attributes.getValue()[1])[0] = 9;
        assertThat((byte[]) entity.attributes().get(1), is(new byte[]{1, 2}));
    }

    @Test
    void invalidAdtRootFailsDuringSnapshotInsteadOfDequeue() throws Exception {
        OracleDataFactory factory = (OracleDataFactory) AqMessageMapper.payloadFactory(config(AqPayloadType.ADT, false));
        OracleData data = factory.create("not an SQL object", Types.VARCHAR);
        AdtMessage incoming = mock(AdtMessage.class);
        when(incoming.getAdtPayload()).thenReturn(data);

        MessagingException failure = assertThrows(MessagingException.class,
                                                  () -> AqMessageMapper.fromNative(incoming, config(AqPayloadType.ADT, false)));

        assertThat(failure.getCause().getMessage(), is("AQ ADT payload must be an Oracle SQL object"));
    }

    @Test
    void xmlIsDetachedAndClosedBeforeDelivery() throws Exception {
        XMLType xml = mock(XMLType.class);
        when(xml.getStringVal()).thenReturn("<order id=\"42\"/>");
        AdtMessage incoming = mock(AdtMessage.class);
        when(incoming.getAdtPayload()).thenReturn(xml);
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());

        AqMessage<?> message = AqMessageMapper.fromNative(incoming, config(AqPayloadType.XML, false));

        assertThat(((AqXml) message.entity()).text(), is("<order id=\"42\"/>"));
        verify(xml).close();
        verify(incoming, never()).getJMSType();
        verify(incoming, never()).getJMSReplyTo();
    }

    @Test
    void customConversionReceivesOnlyDetachedValues() throws Exception {
        AqPayloadConverter converter = new AqPayloadConverter() {
            @Override
            public Object fromPayload(Object payload) {
                return Integer.parseInt((String) payload);
            }

            @Override
            public Object toPayload(Object entity) {
                return entity.toString();
            }
        };
        AqRuntimeConfig config = AqRuntimeConfig.incoming(
                AqConnectorConfig.builder().name("aq").dataSourceName("test-db")
                        .destination("TEST").payloadConverter(converter).buildPrototype(),
                AqIncomingConfig.builder().connector("aq").channelName("test").build());
        TextMessage incoming = mock(TextMessage.class);
        when(incoming.getText()).thenReturn("42");
        when(incoming.getPropertyNames()).thenReturn(Collections.emptyEnumeration());
        assertThat(AqMessageMapper.fromNative(incoming, config).entity(), is(42));

        Session session = mock(Session.class);
        when(session.createTextMessage("42")).thenReturn(mock(TextMessage.class));
        AqMessageMapper.toNative(session, Message.create(42), config);
        verify(session).createTextMessage("42");
    }

    @Test
    void deadLettersPreserveMetadataWithoutExportingLocalFailureDetails() throws Exception {
        Session session = mock(Session.class);
        TextMessage outgoing = mock(TextMessage.class);
        when(session.createTextMessage("body")).thenReturn(outgoing);
        AqMessage<String> source = AqMessage.builder("body").correlationId("order-1")
                .putProperty("count", (short) 2)
                .putProperty("JMSXGroupID", "deliveries")
                .putProperty("JMSXGroupSeq", 3)
                .putProperty(DeadLetterMessage.SOURCE_CHANNEL_HEADER, "previous")
                .build();
        DeadLetterMessage<String> deadLetter = DeadLetterMessage.create(source, "orders", 2,
                                                                       new IllegalStateException("private detail"));
        AqMessageMapper.toNative(session, deadLetter, config(AqPayloadType.JMS, false));
        verify(outgoing).setJMSCorrelationID("order-1");
        verify(outgoing).setObjectProperty("count", (short) 2);
        verify(outgoing).setStringProperty("JMSXGroupID", "deliveries");
        verify(outgoing).setIntProperty("JMSXGroupSeq", 3);
        verify(outgoing).setObjectProperty(DeadLetterMessage.SOURCE_CHANNEL_HEADER, "orders");
        verify(outgoing, never()).setObjectProperty(DeadLetterMessage.SOURCE_CHANNEL_HEADER, "previous");
        verify(outgoing, never()).setObjectProperty(eq(DeadLetterMessage.FAILURE_MESSAGE_METADATA), any());
    }

    private static AqRuntimeConfig config(AqPayloadType type, boolean allowObjectMessages) {
        return AqRuntimeConfig.incoming(AqConnectorConfig.builder().name("aq").dataSourceName("test-db")
                .destination("TEST").payloadType(type)
                                               .allowObjectMessages(allowObjectMessages).buildPrototype(),
                                       AqIncomingConfig.builder().connector("aq").channelName("test").build());
    }

    public record ApplicationDto(String order) implements Serializable { }

    private static final class TrackedObject implements Serializable {
        @Serial
        private static final long serialVersionUID = 1L;
        private static final AtomicInteger SERIALIZATIONS = new AtomicInteger();
        private static final AtomicInteger DESERIALIZATIONS = new AtomicInteger();
        private int quantity;

        @Serial
        private void writeObject(ObjectOutputStream output) throws IOException {
            SERIALIZATIONS.incrementAndGet();
            output.defaultWriteObject();
        }

        @Serial
        private void readObject(ObjectInputStream input) throws IOException, ClassNotFoundException {
            DESERIALIZATIONS.incrementAndGet();
            input.defaultReadObject();
        }
    }
}
