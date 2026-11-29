package com.opspilot.agent;

import java.util.*;
import org.springframework.ai.chat.messages.*;

public final class AnthropicMessageValidator {
  private AnthropicMessageValidator() {}

  public static void validate(List<Message> messages) {
    if (messages.isEmpty() || !(messages.getFirst() instanceof UserMessage))
      throw new IllegalStateException("Conversation must start with user context");
    Set<String> pending = new HashSet<>();
    for (Message message : messages) {
      if (message instanceof AssistantMessage assistant) {
        if (!pending.isEmpty()) throw new IllegalStateException("Missing tool responses");
        if (assistant.getText() == null || assistant.getText().isBlank()) {
          if (!assistant.hasToolCalls()) throw new IllegalStateException("Empty assistant content");
        }
        for (var call : assistant.getToolCalls())
          if (!pending.add(call.id())) throw new IllegalStateException("Duplicate call");
      } else if (message instanceof ToolResponseMessage response) {
        if (pending.isEmpty()) throw new IllegalStateException("Unexpected tool result");
        for (var result : response.getResponses())
          if (!pending.remove(result.id())) throw new IllegalStateException("Mismatched result");
        if (!pending.isEmpty()) throw new IllegalStateException("Partial tool responses");
      } else if (!pending.isEmpty())
        throw new IllegalStateException("Tool results must follow their calls");
    }
    if (!pending.isEmpty()) throw new IllegalStateException("Incomplete conversation");
  }
}
