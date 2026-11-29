package com.opspilot.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TerminalRingBufferTest {
  @Test
  void replaysOnlyNewBytesAcrossWrapAndAllowsSplitUtf8() {
    var ring = new TerminalRingBuffer(8);
    append(ring, "123456");
    append(ring, "终端");

    var replay = ring.replay(6);
    assertThat(replay.start()).isEqualTo(6);
    assertThat(replay.truncated()).isFalse();
    assertThat(new String(replay.bytes(), StandardCharsets.UTF_8)).isEqualTo("终端");
    assertThat(ring.replay(7).bytes()).hasSize(5);
    assertThat(ring.replay(12).bytes()).isEmpty();
    assertThatThrownBy(() -> ring.replay(13)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void dropsUtf8ContinuationBytesAtTruncatedStartAfterOversizedWrite() {
    var ring = new TerminalRingBuffer(5);
    append(ring, "开端abc");

    var replay = ring.replay(0);
    assertThat(replay.start()).isEqualTo(6);
    assertThat(replay.truncated()).isTrue();
    assertThat(new String(replay.bytes(), StandardCharsets.UTF_8)).isEqualTo("abc");
  }

  private void append(TerminalRingBuffer ring, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    ring.append(bytes, bytes.length);
  }
}
