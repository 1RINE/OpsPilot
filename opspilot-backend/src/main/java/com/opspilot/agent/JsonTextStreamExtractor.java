package com.opspilot.agent;

final class JsonTextStreamExtractor {
  private enum State {
    SCAN,
    IN_KEY,
    EXPECT_COLON,
    EXPECT_VALUE_QUOTE,
    IN_TARGET_STRING,
    IN_OTHER_STRING,
    DONE
  }

  private final String targetField;
  private State state = State.SCAN;
  private int depth;
  private boolean expectKey;
  private boolean keyEscaped;
  private boolean otherEscaped;
  private boolean strEscaped;
  private int unicodeRemaining;
  private final StringBuilder keyBuf = new StringBuilder();
  private final StringBuilder unicodeBuf = new StringBuilder(4);

  JsonTextStreamExtractor(String targetField) {
    this.targetField = targetField;
  }

  String feed(String chunk) {
    if (chunk == null || chunk.isEmpty() || state == State.DONE) {
      return "";
    }
    var out = new StringBuilder();
    for (int i = 0; i < chunk.length(); i++) {
      char ch = chunk.charAt(i);
      switch (state) {
        case SCAN -> handleScan(ch);
        case IN_KEY -> handleInKey(ch);
        case EXPECT_COLON -> {
          if (Character.isWhitespace(ch)) {
            continue;
          }
          if (ch == ':') {
            state = State.EXPECT_VALUE_QUOTE;
          } else {
            state = State.SCAN;
            handleScan(ch);
          }
        }
        case EXPECT_VALUE_QUOTE -> {
          if (Character.isWhitespace(ch)) {
            continue;
          }
          if (ch == '"') {
            state = State.IN_TARGET_STRING;
            strEscaped = false;
            unicodeRemaining = 0;
          } else {
            state = State.SCAN;
            handleScan(ch);
          }
        }
        case IN_TARGET_STRING -> handleInTargetString(ch, out);
        case IN_OTHER_STRING -> {
          if (otherEscaped) {
            otherEscaped = false;
          } else if (ch == '\\') {
            otherEscaped = true;
          } else if (ch == '"') {
            state = State.SCAN;
          }
        }
        case DONE -> {
          return out.toString();
        }
      }
      if (state == State.DONE) {
        break;
      }
    }
    return out.toString();
  }

  private void handleScan(char ch) {
    if (ch == '{' || ch == '[') {
      depth++;
      expectKey = (ch == '{' && depth == 1);
    } else if (ch == '}' || ch == ']') {
      depth = Math.max(0, depth - 1);
      expectKey = false;
    } else if (ch == ',' && depth == 1) {
      expectKey = true;
    } else if (ch == ':' && depth == 1) {
      expectKey = false;
    } else if (ch == '"') {
      if (depth == 1 && expectKey) {
        keyBuf.setLength(0);
        keyEscaped = false;
        state = State.IN_KEY;
      } else {
        otherEscaped = false;
        state = State.IN_OTHER_STRING;
      }
    }
  }

  private void handleInKey(char ch) {
    if (keyEscaped) {
      keyEscaped = false;
      keyBuf.append(
          switch (ch) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            default -> ch;
          });
      return;
    }
    if (ch == '\\') {
      keyEscaped = true;
    } else if (ch == '"') {
      if (targetField.contentEquals(keyBuf)) {
        state = State.EXPECT_COLON;
      } else {
        expectKey = false;
        state = State.SCAN;
      }
    } else {
      keyBuf.append(ch);
    }
  }

  private void handleInTargetString(char ch, StringBuilder out) {
    if (unicodeRemaining > 0) {
      unicodeBuf.append(ch);
      unicodeRemaining--;
      if (unicodeRemaining == 0) {
        try {
          out.append((char) Integer.parseInt(unicodeBuf.toString(), 16));
        } catch (NumberFormatException ignored) {
          out.append("\\u").append(unicodeBuf);
        }
        unicodeBuf.setLength(0);
      }
      return;
    }
    if (strEscaped) {
      strEscaped = false;
      switch (ch) {
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case '"' -> out.append('"');
        case '\\' -> out.append('\\');
        case '/' -> out.append('/');
        case 'b' -> out.append('\b');
        case 'f' -> out.append('\f');
        case 'u' -> {
          unicodeRemaining = 4;
          unicodeBuf.setLength(0);
        }
        default -> out.append(ch);
      }
      return;
    }
    if (ch == '\\') {
      strEscaped = true;
    } else if (ch == '"') {
      state = State.DONE;
    } else {
      out.append(ch);
    }
  }
}
