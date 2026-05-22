package com.firstclub.platform.redis;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.serializer.SerializationException;

import static org.assertj.core.api.Assertions.assertThat;

class RedisErrorClassificationTest {

    @Test
    void classify_serializationException_returnsSerialization() {
        assertThat(RedisErrorClassification.classify(new SerializationException("bad json")))
                .isEqualTo(RedisErrorClassification.SERIALIZATION);
    }

    @Test
    void classify_connectionFailureException_returnsUnavailable() {
        assertThat(RedisErrorClassification.classify(
                new RedisConnectionFailureException("connection refused")))
                .isEqualTo(RedisErrorClassification.UNAVAILABLE);
    }

    @Test
    void classify_queryTimeoutException_returnsTransient() {
        assertThat(RedisErrorClassification.classify(new QueryTimeoutException("timed out")))
                .isEqualTo(RedisErrorClassification.TRANSIENT);
    }

    @Test
    void classify_redisSystemException_connectKeyword_returnsUnavailable() {
        assertThat(RedisErrorClassification.classify(
                new RedisSystemException("connect error", new RuntimeException())))
                .isEqualTo(RedisErrorClassification.UNAVAILABLE);
    }

    @Test
    void classify_redisSystemException_refusedKeyword_returnsUnavailable() {
        assertThat(RedisErrorClassification.classify(
                new RedisSystemException("connection refused by server", new RuntimeException())))
                .isEqualTo(RedisErrorClassification.UNAVAILABLE);
    }

    @Test
    void classify_redisSystemException_unreachableKeyword_returnsUnavailable() {
        assertThat(RedisErrorClassification.classify(
                new RedisSystemException("host unreachable", new RuntimeException())))
                .isEqualTo(RedisErrorClassification.UNAVAILABLE);
    }

    @Test
    void classify_redisSystemException_otherMessage_returnsTransient() {
        assertThat(RedisErrorClassification.classify(
                new RedisSystemException("ERR command timeout", new RuntimeException())))
                .isEqualTo(RedisErrorClassification.TRANSIENT);
    }

    @Test
    void classify_redisSystemException_nullMessage_returnsTransient() {
        assertThat(RedisErrorClassification.classify(
                new RedisSystemException(null, new RuntimeException())))
                .isEqualTo(RedisErrorClassification.TRANSIENT);
    }

    @Test
    void classify_unknownRuntimeException_returnsTransient() {
        assertThat(RedisErrorClassification.classify(new RuntimeException("unexpected")))
                .isEqualTo(RedisErrorClassification.TRANSIENT);
    }

    @Test
    void description_unavailable_containsExpectedText() {
        assertThat(RedisErrorClassification.UNAVAILABLE.getDescription())
                .contains("fall back to DB");
    }

    @Test
    void description_transient_containsExpectedText() {
        assertThat(RedisErrorClassification.TRANSIENT.getDescription())
                .contains("retry");
    }

    @Test
    void description_serialization_containsExpectedText() {
        assertThat(RedisErrorClassification.SERIALIZATION.getDescription())
                .contains("evict cache");
    }
}
