package com.opspilot.host;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class AgentFileToolsTest {
  @Test
  void rejectsTraversalAndSensitivePaths() {
    var files = new AgentFileTools(mock(RemoteFiles.class), new ObjectMapper());
    assertThatThrownBy(
            () -> files.validate("read_remote_file", "{\"path\":\"/etc/nginx/../shadow\"}"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
    assertThatThrownBy(
            () -> files.validate("read_remote_file", "{\"path\":\"/etc/nginx/private.key\"}"))
        .isInstanceOf(com.opspilot.common.Api.Problem.class);
  }

  @Test
  void passesFrozenIdentityAndRedactsSecretsBeforeReturningEvidence() throws Exception {
    var remote = mock(RemoteFiles.class);
    when(remote.readContent(1, 2, "/etc/nginx/nginx.conf", "approved-host-identity"))
        .thenReturn(
            new RemoteFiles.Content("/etc/nginx/nginx.conf", "token=do-not-persist;", "sha"));
    var files = new AgentFileTools(remote, new ObjectMapper());
    Object result =
        files.execute(
            1,
            2,
            "read_remote_file",
            "{\"path\":\"/etc/nginx/nginx.conf\"}",
            "approved-host-identity");
    assertThat(new ObjectMapper().writeValueAsString(result))
        .contains("SUCCEEDED", "REDACTED")
        .doesNotContain("do-not-persist");
    verify(remote).readContent(1, 2, "/etc/nginx/nginx.conf", "approved-host-identity");
  }
}
