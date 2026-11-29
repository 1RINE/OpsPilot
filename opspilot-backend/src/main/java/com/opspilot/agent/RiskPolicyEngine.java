package com.opspilot.agent;

import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class RiskPolicyEngine {
  public enum Level {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
  }

  public record Assessment(Level level, List<String> matchedRules) {}

  private record Rule(String name, Level level, Pattern pattern) {}

  private final List<Rule> rules =
      List.of(
          rule(
              "destructive-system-operation",
              Level.CRITICAL,
              "(?:mkfs\\.|\\bdd\\s+.*of=/dev/|\\b(?:shutdown|reboot)\\b|iptables\\s+-F|chmod\\s+-R\\s+777\\s+/|rm\\s+-[a-z]*r[a-z]*f.*(?:\\s/|/\\*|\\$)|(?:curl|wget).*\\|.*\\b(?:sh|bash)\\b)"),
          rule(
              "service-or-persistent-change",
              Level.HIGH,
              "(?:systemctl\\s+(?:stop|restart|disable)|kill\\s+-9|sed\\s+-i|\\b(?:DROP|TRUNCATE)\\b|DELETE\\s+FROM|docker\\s+(?:rm|rmi|system\\s+prune)|>.*?/etc/)"),
          rule(
              "write-or-package-change",
              Level.MEDIUM,
              "(?:[>]|\\b(?:chmod|chown|chgrp)\\b|\\b(?:apt|yum|dnf)\\b|pip\\s+install)"));

  private static Rule rule(String name, Level level, String regex) {
    return new Rule(name, level, Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
  }

  public List<Map<String, Object>> snapshot() {
    return rules.stream()
        .map(
            rule ->
                Map.<String, Object>of(
                    "name",
                    rule.name(),
                    "level",
                    rule.level().name(),
                    "pattern",
                    rule.pattern().pattern()))
        .toList();
  }

  public Assessment classify(String command) {
    String normalized = command.strip().replaceAll("\\s+", " ");
    var matched = new ArrayList<String>();
    Level level = Level.LOW;
    for (var rule : rules)
      if (rule.pattern().matcher(normalized).find()) {
        matched.add(rule.name());
        if (rule.level().ordinal() > level.ordinal()) level = rule.level();
      }
    if (matched.isEmpty() && !com.opspilot.host.ProbeExecutor.COMMANDS.containsValue(normalized)) {
      matched.add("unregistered-command");
      level = Level.HIGH;
    }
    return new Assessment(level, List.copyOf(matched));
  }
}
