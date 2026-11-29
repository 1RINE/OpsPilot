package com.opspilot.ssh;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface SessionMapper {
  record Info(
      String id, long hostId, String title, String status, int cols, int rows, Instant createdAt) {}

  @Insert(
      """
            INSERT INTO ssh_session (id, user_id, host_id, title, status, cols, pty_rows)
            VALUES (#{id}, #{owner}, #{hostId}, #{title}, 'ACTIVE', #{cols}, #{rows})
            """)
  void create(String id, long owner, long hostId, String title, int cols, int rows);

  @Select(
      """
            SELECT id, host_id, title, status, cols, pty_rows AS `rows`, created_at FROM ssh_session
            WHERE user_id = #{owner} ORDER BY (status = 'ACTIVE') DESC, created_at DESC LIMIT 100
            """)
  List<Info> list(long owner);

  @Select(
      """
            SELECT id, host_id, title, status, cols, pty_rows AS `rows`, created_at FROM ssh_session
            WHERE id = #{id} AND user_id = #{owner}
            """)
  Info find(long owner, String id);

  @Update(
      """
            UPDATE ssh_session SET status = #{status}, closed_at = CURRENT_TIMESTAMP(6),
              last_active_at = CURRENT_TIMESTAMP(6) WHERE id = #{id} AND status = 'ACTIVE'
            """)
  void finish(String id, String status);

  @Update(
      """
            UPDATE ssh_session SET cols = #{cols}, pty_rows = #{rows}, last_active_at = CURRENT_TIMESTAMP(6)
            WHERE id = #{id} AND status = 'ACTIVE'
            """)
  void resize(String id, int cols, int rows);

  @Update(
      """
            UPDATE ssh_session SET status = 'DISCONNECTED', closed_at = CURRENT_TIMESTAMP(6)
            WHERE status = 'ACTIVE'
            """)
  void disconnectOld();
}
