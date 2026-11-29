package com.opspilot.ssh;

class TerminalRingBuffer {
  private final byte[] buffer;
  private long end;

  TerminalRingBuffer(int capacity) {
    buffer = new byte[capacity];
  }

  synchronized void append(byte[] bytes, int count) {
    int retained = Math.min(buffer.length, count);
    long start = end + count - retained;
    int index = (int) (start % buffer.length);
    int first = Math.min(retained, buffer.length - index);
    System.arraycopy(bytes, count - retained, buffer, index, first);
    System.arraycopy(bytes, count - retained + first, buffer, 0, retained - first);
    end += count;
  }

  synchronized Replay replay(long offset) {
    if (offset < 0 || offset > end) {
      throw new IllegalArgumentException("Invalid terminal offset");
    }
    long oldest = Math.max(0, end - buffer.length);
    boolean truncated = offset < oldest;
    long start = Math.max(offset, oldest);
    if (truncated) {
      while (start < end && (buffer[(int) (start % buffer.length)] & 0xc0) == 0x80) {
        start++;
      }
    }
    var bytes = new byte[(int) (end - start)];
    int index = (int) (start % buffer.length);
    int first = Math.min(bytes.length, buffer.length - index);
    System.arraycopy(buffer, index, bytes, 0, first);
    System.arraycopy(buffer, 0, bytes, first, bytes.length - first);
    return new Replay(start, bytes, truncated);
  }

  synchronized long end() {
    return end;
  }

  record Replay(long start, byte[] bytes, boolean truncated) {}
}
