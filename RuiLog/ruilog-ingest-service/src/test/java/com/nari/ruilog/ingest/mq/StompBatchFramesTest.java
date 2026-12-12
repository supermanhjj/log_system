package com.nari.ruilog.ingest.mq;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * STOMP 批量帧单测：不连 broker，只校验拼出来的字节。
 *
 * <p>关键口径：
 * <ul>
 *   <li>一批只带 1 个 receipt（挂在最后一帧），否则 broker 仍会回 N 个回执；</li>
 *   <li>事务模式下每条都带同一个 transaction 头，broker 才能整批提交；</li>
 *   <li>content-length 按 UTF-8 字节数，中文日志不能按字符数算，否则帧边界会错。</li>
 * </ul>
 */
class StompBatchFramesTest {

    @Test
    @DisplayName("整批只带一个回执，且每条都进同一个事务")
    void oneReceiptPerBatch() {
        List<String> bodies = List.of("{\"a\":1}", "{\"a\":2}", "{\"a\":3}");
        String text = new String(StompConnection.batchFrames("/queue/ruilog.logs.raw", bodies,
                true, "application/json", "i6000", "tx-1", "rid-1"), StandardCharsets.UTF_8);

        assertThat(count(text, "SEND\n")).isEqualTo(3);
        assertThat(count(text, "receipt:rid-1")).isEqualTo(1);
        assertThat(count(text, "transaction:tx-1")).isEqualTo(3);
        assertThat(count(text, "tenant:i6000")).isEqualTo(3);
    }

    @Test
    @DisplayName("content-length 按 UTF-8 字节数，中文不会被截断")
    void contentLengthCountsBytes() {
        String body = "{\"message\":\"中文日志\",\"n\":1}";
        String text = new String(StompConnection.batchFrames("/queue/q", List.of(body),
                true, "application/json", "", null, null), StandardCharsets.UTF_8);

        int expected = body.getBytes(StandardCharsets.UTF_8).length;
        assertThat(text).contains("content-length:" + expected + "\n\n");
        assertThat(text).contains(body);
    }

    @Test
    @DisplayName("不开事务时不带 transaction 头，回执仍只有 1 个")
    void plainBatchHasNoTransaction() {
        String text = new String(StompConnection.batchFrames("/queue/q", List.of("{}", "{}"),
                true, "application/json", "t1", null, "rid"), StandardCharsets.UTF_8);
        assertThat(text).doesNotContain("transaction:");
        assertThat(count(text, "receipt:rid")).isEqualTo(1);
    }

    private static int count(String text, String token) {
        int n = 0;
        int from = 0;
        while ((from = text.indexOf(token, from)) >= 0) {
            n++;
            from += token.length();
        }
        return n;
    }
}
