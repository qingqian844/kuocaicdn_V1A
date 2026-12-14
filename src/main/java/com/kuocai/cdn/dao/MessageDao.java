package com.kuocai.cdn.dao;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.kuocai.cdn.entity.Message;
import org.springframework.stereotype.Repository;
import org.apache.ibatis.annotations.*;
import java.util.List;

/**
 * (Message)数据库访问层
 *
 * @author makejava
 * @since 2023-05-11 15:48:32
 */
@Repository
public interface MessageDao extends BaseMapper<Message> {
    /** Trusted original owner only: current locking reads also work inside an older outer SQL transaction. */
    @Select({"<script>SELECT id,send_user_id,receive_user_id,title,message,status,create_time,update_time FROM message WHERE id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> ORDER BY id FOR UPDATE</script>"})
    @ResultMap("nativeInboxMessage")
    List<Message> inboxOwnerRowsLocked(@Param("ids")java.util.Collection<? extends java.io.Serializable> ids);
    /** Fixed native recipient predicates. Neither field names nor SQL come from a package. */
    @Select({"<script>SELECT id,send_user_id,receive_user_id,title,message,status,create_time,update_time FROM message WHERE receive_user_id=#{actor}",
        "<if test=\"status != 'all'\"> AND status=#{status}</if>",
        "<if test=\"beforeId != null\"> AND id &lt; #{beforeId}</if>",
        "ORDER BY id DESC LIMIT #{limit} FOR UPDATE</script>"})
    @Results(id="nativeInboxMessage",value={@Result(column="send_user_id",property="sendUserId"),@Result(column="receive_user_id",property="receiveUserId"),@Result(column="create_time",property="createTime"),@Result(column="update_time",property="updateTime")})
    List<Message> inboxPage(@Param("actor")Long actor,@Param("status")String status,@Param("beforeId")Long beforeId,@Param("limit")int limit);

    @Select("SELECT id,send_user_id,receive_user_id,title,message,status,create_time,update_time FROM message WHERE id=#{messageId} AND receive_user_id=#{actor} FOR UPDATE")
    @ResultMap("nativeInboxMessage")
    Message inboxOwnedLocked(@Param("actor")Long actor,@Param("messageId")Long messageId);

    @Select("SELECT COUNT(*) FROM message WHERE receive_user_id=#{actor} AND status='unread'")
    Long inboxUnreadCount(@Param("actor")Long actor);

    @Update("UPDATE message SET status='read',update_time=CURRENT_TIMESTAMP WHERE id=#{messageId} AND receive_user_id=#{actor} AND status='unread'")
    int inboxMarkOwnedRead(@Param("actor")Long actor,@Param("messageId")Long messageId);

    @Select({"<script>SELECT id,send_user_id,receive_user_id,title,message,status,create_time,update_time FROM message WHERE receive_user_id=#{actor} AND id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> ORDER BY id FOR UPDATE</script>"})
    @ResultMap("nativeInboxMessage")
    List<Message> inboxOwnedBatchLocked(@Param("actor")Long actor,@Param("ids")List<Long> ids);
    @Select("SELECT id,send_user_id,receive_user_id,title,message,status,create_time,update_time FROM message WHERE receive_user_id=#{actor} AND status='unread' AND id <= #{maxId} ORDER BY id LIMIT #{limit} FOR UPDATE")
    @ResultMap("nativeInboxMessage")
    List<Message> inboxUnreadStepLocked(@Param("actor")Long actor,@Param("maxId")Long maxId,@Param("limit")int limit);
    @Select("SELECT id FROM message WHERE receive_user_id=#{actor} AND status='unread' AND id <= #{maxId} ORDER BY id LIMIT #{limit} FOR UPDATE")
    List<Long> inboxUnreadIdsStepLocked(@Param("actor")Long actor,@Param("maxId")Long maxId,@Param("limit")int limit);
    @Update({"<script>UPDATE message SET status='read',update_time=CURRENT_TIMESTAMP WHERE receive_user_id=#{actor} AND status='unread' AND id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>"})
    int inboxMarkOwnedBatchRead(@Param("actor")Long actor,@Param("ids")List<Long> ids);
    @Delete({"<script>DELETE FROM message WHERE receive_user_id=#{actor} AND id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>"})
    int inboxDeleteOwnedBatch(@Param("actor")Long actor,@Param("ids")List<Long> ids);
    @Update("UPDATE message SET status='read',update_time=CURRENT_TIMESTAMP WHERE receive_user_id=#{actor} AND status='unread'")
    int inboxMarkAllOwnedRead(@Param("actor")Long actor);
}

