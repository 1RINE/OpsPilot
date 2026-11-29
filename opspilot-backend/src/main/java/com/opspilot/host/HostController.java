package com.opspilot.host;

import com.opspilot.auth.AuthController;
import com.opspilot.common.Api;
import jakarta.validation.Valid;
import java.util.List;
import java.util.concurrent.Callable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/hosts")
public class HostController {
  private final HostService hosts;
  private final HostTelemetry telemetry;

  public HostController(HostService hosts, HostTelemetry telemetry) {
    this.hosts = hosts;
    this.telemetry = telemetry;
  }

  @GetMapping
  Api.Response<List<HostService.HostView>> list(@AuthenticationPrincipal Jwt jwt) {
    return new Api.Response<>(hosts.list(AuthController.owner(jwt)));
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  Api.Response<HostService.HostView> create(
      @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody HostService.HostInput input) {
    return new Api.Response<>(hosts.create(AuthController.owner(jwt), input));
  }

  @PutMapping("/{id}")
  Api.Response<HostService.HostView> update(
      @AuthenticationPrincipal Jwt jwt,
      @PathVariable long id,
      @Valid @RequestBody HostService.HostInput input) {
    return new Api.Response<>(hosts.update(AuthController.owner(jwt), id, input));
  }

  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
    hosts.delete(AuthController.owner(jwt), id);
  }

  @PostMapping("/{id}/check")
  Callable<Api.Response<Boolean>> check(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
    return () -> {
      telemetry.check(AuthController.owner(jwt), id);
      return new Api.Response<>(true);
    };
  }

  @PostMapping("/{id}/telemetry")
  Callable<Api.Response<HostTelemetry.Snapshot>> collect(
      @AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
    return () -> new Api.Response<>(telemetry.collect(AuthController.owner(jwt), id));
  }
}
