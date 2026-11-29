package com.opspilot.host;

import static org.assertj.core.api.Assertions.*;

import com.opspilot.common.Api;
import org.junit.jupiter.api.Test;

class RemoteFilesTest {
  @Test
  void formatsUnixPermissionsFromModeMask() {
    assertThat(RemoteFiles.formatMode(true, 0755)).isEqualTo("drwxr-xr-x");
    assertThat(RemoteFiles.formatMode(false, 0644)).isEqualTo("-rw-r--r--");
    assertThat(RemoteFiles.formatMode(false, 0600)).isEqualTo("-rw-------");
  }

  @Test
  void sanitizesUploadedFilenames() {
    assertThat(RemoteFiles.sanitizeFilename("nginx.conf")).isEqualTo("nginx.conf");
    assertThat(RemoteFiles.sanitizeFilename(" 日志.txt ")).isEqualTo("日志.txt");
    assertThatThrownBy(() -> RemoteFiles.sanitizeFilename("../a")).isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> RemoteFiles.sanitizeFilename("a/b")).isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> RemoteFiles.sanitizeFilename("a\\b")).isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> RemoteFiles.sanitizeFilename("..")).isInstanceOf(Api.Problem.class);
    assertThatThrownBy(() -> RemoteFiles.sanitizeFilename("  ")).isInstanceOf(Api.Problem.class);
  }
}
