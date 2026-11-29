package com.opspilot.agent;

import org.springframework.stereotype.Component;

@Component
public class TokenEstimator {
  public long estimate(String text) {
    long cjk =
        text.codePoints()
            .filter(code -> Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN)
            .count();
    return Math.max(1, (long) Math.ceil((cjk / 1.5 + (text.length() - cjk) / 4.0) * 1.15) + 32);
  }

  public double calibration(Number actual, Number estimated) {
    if (actual == null || estimated == null || estimated.longValue() <= 0) return 1;
    return Math.clamp(actual.doubleValue() / estimated.doubleValue(), 1, 3);
  }
}
