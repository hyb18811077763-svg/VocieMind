package com.xiaomi.eagle.contract.test;

import com.rabbitmq.client.Channel;
import com.xiaomi.eagle.contract.auth.HmacServiceSigner;
import com.xiaomi.eagle.contract.auth.RedisScopeRefStore;
import com.xiaomi.eagle.contract.auth.ScopeAuthException;
import com.xiaomi.eagle.contract.auth.ScopeRefRecord;
import com.xiaomi.eagle.contract.auth.ScopeRefToken;
import com.xiaomi.eagle.contract.auth.ScopeRefTokenCodec;
import com.xiaomi.eagle.contract.mq.RabbitMqTopology;
import com.xiaomi.eagle.contract.mq.ReliableRabbitPublisher;
import com.xiaomi.eagle.contract.mq.SteppedRetryHandler;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContractSecurityAndMqTest {

    private static final String SECRET = "voicemind-test-secret-key-20261206-strong";

    @Test
    void scopeTokenSignVerifyAndRevocationFailClosed() {
        Instant now = Instant.ofEpochSecond(1_765_000_000L);
        ScopeRefToken token = new ScopeRefToken("demo", "ds:电商:official", "voicemind-analytics",
                now.plusSeconds(300).getEpochSecond(), "sr-1", 1L, now.getEpochSecond());
        String compact = ScopeRefTokenCodec.encode(token, SECRET);

        ScopeRefToken decoded = ScopeRefTokenCodec.verifyAndDecode(compact, SECRET, "voicemind-analytics");
        assertEquals("demo", decoded.sub());
        assertEquals("sr-1", decoded.scopeRef());

        ScopeAuthException audEx = assertThrows(ScopeAuthException.class,
                () -> ScopeRefTokenCodec.verifyAndDecode(compact, SECRET, "other-service"));
        assertEquals(403, audEx.getHttpStatus());

        StringRedisTemplate reader = Mockito.mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        when(reader.opsForValue()).thenReturn(ops);
        when(ops.get(RedisScopeRefStore.KEY_AUTH_VERSION_PREFIX + "demo")).thenReturn("2");

        RedisScopeRefStore store = new RedisScopeRefStore(null, reader);
        ScopeAuthException revoked = assertThrows(ScopeAuthException.class,
                () -> store.verifyTokenAndRecord(compact, SECRET, "voicemind-analytics", now));
        assertEquals("SCOPE_AUTH_REVOKED", revoked.getCode());
    }

    @Test
    void redisStoreFailsClosedWhenRedisUnavailable() {
        StringRedisTemplate reader = Mockito.mock(StringRedisTemplate.class);
        when(reader.opsForValue()).thenThrow(new RuntimeException("Connection refused"));
        RedisScopeRefStore store = new RedisScopeRefStore(null, reader);

        ScopeRefToken token = new ScopeRefToken("demo", "ds:电商:official", "voicemind-analytics",
                Instant.now().plusSeconds(300).getEpochSecond(), "sr-1", 1L, Instant.now().getEpochSecond());
        String compact = ScopeRefTokenCodec.encode(token, SECRET);

        ScopeAuthException ex = assertThrows(ScopeAuthException.class,
                () -> store.verifyTokenAndRecord(compact, SECRET, "voicemind-analytics", Instant.now()));
        assertEquals(503, ex.getHttpStatus());
    }

    @Test
    void scopeRecordEnforcesExactSkusUnlessAllSkus() {
        ScopeRefRecord narrowed = new ScopeRefRecord("sr-1", "alice", "ds:电商:official",
                List.of("7001", "7002"), false, List.of(), 1L, 100L, 700L, "v1");
        assertTrue(narrowed.allowsSkus(List.of("7001")));
        assertFalse(narrowed.allowsSkus(List.of("7001", "9999")));
        assertFalse(narrowed.allowsSkus(List.of()));

        ScopeRefRecord all = new ScopeRefRecord("sr-2", "demo", "ds:电商:official",
                List.of(), true, List.of(), 1L, 100L, 700L, "v1");
        assertTrue(all.allowsSkus(List.of("9999")));
    }

    @Test
    void hmacGatewayAndServiceVerification() {
        long now = 1_765_000_000_000L;
        String gwHeader = HmacServiceSigner.signGatewayUser(SECRET, "demo", now, "trace-1");
        assertTrue(HmacServiceSigner.verifyGatewayUser(SECRET, "demo", gwHeader, "trace-1", now + 1000));
        assertFalse(HmacServiceSigner.verifyGatewayUser(SECRET, "evil", gwHeader, "trace-1", now + 1000));

        String svcSig = HmacServiceSigner.signService(SECRET, "voicemind-ai", now, "demo", "trace-2");
        assertTrue(HmacServiceSigner.verifyService(SECRET, "voicemind-ai", now, "demo", "trace-2", svcSig, now));
        assertFalse(HmacServiceSigner.verifyService(SECRET, "voicemind-ai", now, "demo", "trace-2", svcSig,
                now + 300_000L));
    }

    @Test
    void steppedRetryRoutesToNextDelayTierAndThenDlq() throws Exception {
        ReliableRabbitPublisher publisher = Mockito.mock(ReliableRabbitPublisher.class);
        when(publisher.publish(anyString(), anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(new ReliableRabbitPublisher.PublishReceipt("evt-1", "att-1"));
        Channel channel = Mockito.mock(Channel.class);
        SteppedRetryHandler handler = new SteppedRetryHandler(publisher);

        MessageProperties props1 = new MessageProperties();
        props1.setDeliveryTag(10L);
        props1.setHeader(RabbitMqTopology.HEADER_EVENT_ID, "evt-1");
        props1.setHeader(RabbitMqTopology.HEADER_RETRY_COUNT, 0);
        Message msg1 = new Message("{\"ok\":true}".getBytes(), props1);

        handler.handleRetryOrDlq(msg1, channel, RabbitMqTopology.RK_REPORT_PUBLISHED, 3, "temp err");
        verify(publisher).publish(eq(RabbitMqTopology.EXCHANGE_RETRY),
                eq(RabbitMqTopology.retryRoutingKey(RabbitMqTopology.RK_REPORT_PUBLISHED, 0)),
                eq("evt-1"), anyString(), anyString(), anyMap());
        verify(channel).basicAck(10L, false);

        MessageProperties props2 = new MessageProperties();
        props2.setDeliveryTag(11L);
        props2.setHeader(RabbitMqTopology.HEADER_EVENT_ID, "evt-1");
        props2.setHeader(RabbitMqTopology.HEADER_RETRY_COUNT, 3);
        Message msg2 = new Message("{\"ok\":true}".getBytes(), props2);

        handler.handleRetryOrDlq(msg2, channel, RabbitMqTopology.RK_REPORT_PUBLISHED, 3, "exhausted");
        verify(publisher).publish(eq(RabbitMqTopology.EXCHANGE_DLX),
                eq(RabbitMqTopology.dlqRoutingKey(RabbitMqTopology.RK_REPORT_PUBLISHED)),
                eq("evt-1"), anyString(), anyString(), anyMap());
        verify(channel).basicAck(11L, false);
    }

    @Test
    void declarablesIncludeQuorumAndRetryQueues() {
        var declarables = RabbitMqTopology.fullDeclarables(true);
        assertTrue(declarables.getDeclarables().size() > 15);
    }
}
