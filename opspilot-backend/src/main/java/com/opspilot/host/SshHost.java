package com.opspilot.host;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("ssh_host")
public class SshHost {
  @TableId(type = IdType.AUTO)
  Long id;

  long userId;
  Long agentHostId;
  String name;
  String hostname;
  String verifiedHostKey;
  int port;
  String username;
  AuthType authType;
  String encryptedSecret;
  String secretIv;
  String encryptedPassphrase;
  String passphraseIv;
  String osInfoJson;
  Instant lastSeenAt;

  public enum AuthType {
    PASSWORD,
    PRIVATE_KEY
  }

  public long id() {
    return id;
  }

  public long userId() {
    return userId;
  }

  public String name() {
    return name;
  }
}
