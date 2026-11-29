package com.opspilot.auth;

import java.time.Instant;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserMapper {
  record User(long id, String username, String passwordHash) {}

  record Profile(long id, String username, String displayName, String avatarData, Instant createdAt) {}

  @Select(
      "SELECT id, username, password_hash FROM sys_user WHERE username = #{username} AND status = 'ACTIVE'")
  User findActive(String username);

  @Select(
      "SELECT id, username, password_hash FROM sys_user WHERE id = #{id} AND status = 'ACTIVE'")
  User findById(long id);

  @Select(
      "SELECT id, username, display_name, avatar_data, created_at FROM sys_user WHERE id = #{id} AND status = 'ACTIVE'")
  Profile findProfile(long id);

  @Select("SELECT COUNT(*) FROM sys_user")
  int count();

  @Insert("INSERT INTO sys_user (username, password_hash) VALUES (#{username}, #{hash})")
  void create(@Param("username") String username, @Param("hash") String hash);

  @Update(
      "UPDATE sys_user SET display_name = #{displayName}, avatar_data = #{avatarData} WHERE id = #{id} AND status = 'ACTIVE'")
  int updateProfile(
      @Param("id") long id,
      @Param("displayName") String displayName,
      @Param("avatarData") String avatarData);

  @Update("UPDATE sys_user SET password_hash = #{hash} WHERE id = #{id} AND status = 'ACTIVE'")
  int updatePassword(@Param("id") long id, @Param("hash") String hash);
}
