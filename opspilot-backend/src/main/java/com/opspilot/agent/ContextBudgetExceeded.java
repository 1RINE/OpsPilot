package com.opspilot.agent;

public class ContextBudgetExceeded extends RuntimeException {
  public ContextBudgetExceeded(String message) {
    super(message);
  }
}
