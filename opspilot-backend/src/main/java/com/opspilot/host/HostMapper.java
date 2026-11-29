package com.opspilot.host;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface HostMapper extends BaseMapper<SshHost> {
  @Select(
      "SELECT h.* FROM ssh_host h JOIN sys_user u ON u.id=h.user_id WHERE h.id = #{id} AND h.user_id = #{owner} AND u.status='ACTIVE'")
  SshHost find(long owner, long id);

  @Select(
      "SELECT h.* FROM ssh_host h JOIN sys_user u ON u.id=h.user_id WHERE h.id = #{id} AND h.user_id = #{owner} AND u.status='ACTIVE' FOR UPDATE")
  SshHost lock(long owner, long id);

  @Update(
      """
            UPDATE ssh_host SET name = #{name}, hostname = #{hostname}, port = #{port}, username = #{username},
              verified_host_key = #{verifiedHostKey}, auth_type = #{authType}, encrypted_secret = #{encryptedSecret},
              secret_iv = #{secretIv}, encrypted_passphrase = #{encryptedPassphrase}, passphrase_iv = #{passphraseIv},
              os_info_json = #{osInfoJson}, last_seen_at = #{lastSeenAt}, agent_host_id = #{agentHostId}
            WHERE id = #{id} AND user_id = #{userId}
            """)
  void replace(SshHost host);

  @Update(
      """
            UPDATE ssh_host SET os_info_json = #{snapshot}, last_seen_at = CURRENT_TIMESTAMP(6)
            WHERE id = #{id} AND user_id = #{owner} AND secret_iv = #{iv}
            """)
  int recordSnapshot(long owner, long id, String iv, String snapshot);

  @Update(
      """
            UPDATE ssh_host SET last_seen_at = CURRENT_TIMESTAMP(6)
            WHERE id = #{id} AND user_id = #{owner} AND secret_iv = #{iv}
            """)
  int recordConnection(long owner, long id, String iv);

  @Select("SELECT COUNT(*) FROM ssh_host WHERE agent_host_id=#{id}")
  int agentReferences(long id);

  @Select("SELECT COUNT(*) FROM ssh_session WHERE host_id = #{id} AND status = 'ACTIVE'")
  int activeSessions(long id);
}
