package com.opspilot.ssh;

import com.opspilot.auth.AuthController;
import com.opspilot.common.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/sessions")
class SessionController {
  private final SshSessions sessions;

  SessionController(SshSessions sessions) {
    this.sessions = sessions;
  }

  record Start(@Min(1) long hostId, @Min(2) @Max(500) int cols, @Min(2) @Max(250) int rows) {}

  @GetMapping
  Api.Response<List<SessionMapper.Info>> list(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(sessions.list(AuthController.owner(jwt)));
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  Callable<Api.Response<SessionMapper.Info>> start(
      @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Start input) {
    return () ->
        new Api.Response<>(
            sessions.start(AuthController.owner(jwt), input.hostId(), input.cols(), input.rows()));
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  Callable<Void> close(@AuthenticationPrincipal Jwt jwt, @PathVariable String id) {
    return () -> {
      sessions.close(AuthController.owner(jwt), id);
      return null;
    };
  }
}
