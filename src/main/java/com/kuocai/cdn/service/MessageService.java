package com.kuocai.cdn.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.constant.KuoCaiConstants;
import com.kuocai.cdn.dao.MessageDao;
import com.kuocai.cdn.dto.datatable.DataTableQuery;
import com.kuocai.cdn.entity.Message;
import com.kuocai.cdn.entity.SysUser;
import com.kuocai.cdn.entity.WorkOrder;
import com.kuocai.cdn.enumeration.MessageStatus;
import com.kuocai.cdn.service.base.BaseService;
import com.kuocai.cdn.service.base.VoData;
import com.kuocai.cdn.util.Assert;
import com.kuocai.cdn.util.JedisUtil;
import com.kuocai.cdn.vo.MessageVo;
import com.kuocai.cdn.plugin.message.NativeInboxMessageStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.*;
import java.io.Serializable;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;


/**
 * (Message)服务
 *
 * @author makejava
 * @since 2023-05-11 15:48:31
 */
@Service
public class MessageService extends BaseService<Message> implements VoData<Message, MessageVo> {

    @Autowired
    protected MessageDao dao;
    private NativeInboxMessageStore inboxStore;
    @Autowired(required=false) public void setNativeInboxStore(NativeInboxMessageStore store){this.inboxStore=store;}
    public boolean inboxStoreConfigured(NativeInboxMessageStore store){return inboxStore==store;}

    /** Explicit owner transactions also cover same-class send/read calls and legacy controllers.
     * Tracking continues when the plugin flags are off. No uploaded/package code runs here. */
    private <T>T track(Supplier<List<Message>> before,Supplier<T> mutation,Supplier<List<Message>> after){
        if(inboxStore==null)return mutation.get();
        return inboxStore.transaction(()->{List<Message> old=before.get();T result=mutation.get();List<Message> current=after.get();
            Map<Long,String>a=states(old),b=states(current);if(!a.equals(b)){Set<Long> recipients=new HashSet<>();for(Message row:old)recipients.add(row.getReceiveUserId());for(Message row:current)recipients.add(row.getReceiveUserId());inboxStore.advance(recipients);}return result;});
    }
    private Map<Long,String> states(List<Message> rows){Map<Long,String> out=new HashMap<>();for(Message row:rows)out.put(row.getId(),JSONObject.toJSONString(row));return out;}
    private List<Message> one(Message row){return row==null?Collections.emptyList():Collections.singletonList(row);}
    private List<Message> actual(Collection<? extends Serializable> ids){return ids==null||ids.isEmpty()?Collections.emptyList():dao.inboxOwnerRowsLocked(ids);}
    @Override public Message save(Message input){final Message[] saved={null};return track(()->input.getId()==null?Collections.emptyList():actual(Collections.singletonList(input.getId())),()->{saved[0]=super.save(input);return saved[0];},()->one(saved[0]));}
    @Override public int deleteById(Serializable id){return track(()->actual(Collections.singletonList(id)),()->super.deleteById(id),Collections::emptyList);}
    @Override public int deleteByIds(Collection<? extends Serializable> ids){if(ids==null||ids.isEmpty())return 0;return track(()->actual(ids),()->super.deleteByIds(ids),Collections::emptyList);}
    @Override public int updateObjByIds(List<Long> ids,Message patch){if(ids==null||ids.isEmpty())return 0;return track(()->actual(ids),()->super.updateObjByIds(ids,patch),()->actual(ids));}

    // Native inbox bridge supplies a freshly authenticated actor inside its source transaction.
    // These narrow methods share the original table/mapper with the legacy controller and header.
    public List<Message> inboxPage(Long actor,String status,Long beforeId,int limit){return dao.inboxPage(actor,status,beforeId,limit);}
    public Message inboxOwnedLocked(Long actor,Long messageId){return dao.inboxOwnedLocked(actor,messageId);}
    public long inboxUnreadCount(Long actor){Long value=dao.inboxUnreadCount(actor);if(value==null)throw new IllegalStateException("原消息未返回未读计数");return value;}
    public int inboxMarkOwnedRead(Long actor,Long messageId){return inboxMarkOwnedBatchRead(actor,Collections.singletonList(messageId));}
    public List<Message> inboxOwnedBatchLocked(Long actor,List<Long> ids){return dao.inboxOwnedBatchLocked(actor,ids);}
    public List<Message> inboxUnreadStepLocked(Long actor,Long maxId,int limit){return dao.inboxUnreadStepLocked(actor,maxId,limit);}
    public List<Long> inboxUnreadIdsStepLocked(Long actor,Long maxId,int limit){return dao.inboxUnreadIdsStepLocked(actor,maxId,limit);}
    public int inboxMarkOwnedBatchRead(Long actor,List<Long> ids){if(ids.isEmpty())return 0;Supplier<Integer> write=()->{int changed=dao.inboxMarkOwnedBatchRead(actor,ids);if(changed>0&&inboxStore!=null)inboxStore.advance(Collections.singletonList(actor));return changed;};return inboxStore==null?write.get():inboxStore.transaction(write);}
    public int inboxDeleteOwnedBatch(Long actor,List<Long> ids){if(ids.isEmpty())return 0;Supplier<Integer> write=()->{int changed=dao.inboxDeleteOwnedBatch(actor,ids);if(changed>0&&inboxStore!=null)inboxStore.advance(Collections.singletonList(actor));return changed;};return inboxStore==null?write.get():inboxStore.transaction(write);}

    @Resource
    private SysUserService sysUserService;

    @Resource
    private WorkOrderService workOrderService;

    /**
     * 重写Datatable查询接口
     *
     * @param query 查询参数
     * @return 响应
     */
    @Override
    public JSONObject queryForDatatables(Long userId, DataTableQuery query) {
        JSONObject jsonObject = null;
        if (Assert.isEmpty(userId)) {
            jsonObject = super.queryForDatatables(query);
        } else {
            jsonObject = super.queryForDatatables(userId, query, "receive_user_id");
        }
        JSONArray jsonArray = jsonObject.getJSONArray("data");
        jsonObject.put("data", convert2Vo(jsonArray.toJavaList(Message.class)));
        return jsonObject;
    }

    /**
     * 转为Vo对象
     *
     * @param messages 消息列表
     * @return VO列表
     */
    @Override
    public List<MessageVo> convert2Vo(List<Message> messages) {
        if (Assert.isEmpty(messages)) {
            return new ArrayList<>();
        }
        ArrayList<MessageVo> messageVos = new ArrayList<>();
        List<Long> userIds = messages.stream().flatMap(message -> Stream.of(message.getReceiveUserId(), message.getSendUserId())).distinct().collect(Collectors.toList());
        List<SysUser> sysUsers = sysUserService.queryByIds(userIds);
        Map<Long, SysUser> sysUserMap = sysUsers.stream().collect(Collectors.toMap(SysUser::getId, u -> u));
        for (Message message : messages) {
            String jsonString = JSONObject.toJSONString(message);
            MessageVo messageVo = JSONObject.parseObject(jsonString, MessageVo.class);
            SysUser sendUser = sysUserMap.get(messageVo.getSendUserId());
            SysUser receiveUser = sysUserMap.get(messageVo.getReceiveUserId());
            messageVo.setSendUserName(sendUser.getUserName());
            messageVo.setSendUserImg(sendUser.getImg());
            messageVo.setReceiveUserName(receiveUser.getUserName());
            messageVo.setReceiveUserImg(receiveUser.getImg());
            messageVos.add(messageVo);
        }
        return messageVos;
    }

    /**
     * 获取用户未读消息
     *
     * @param userId 用户ID
     */
    public List<Message> queryUnReadMessages(Long userId) {
        Message queryParam = Message.builder().receiveUserId(userId).status(MessageStatus.UNREAD.getCode()).build();
        // 查询当前用户的全部消息
        return queryByObj(queryParam);
    }

    /**
     * 获取用户未读消息
     *
     * @param userId 用户ID
     */
    public List<MessageVo> queryUnReadMessagesVo(Long userId) {
        if (Assert.isEmpty(userId)) {
            return new ArrayList<>();
        }
        List<Message> messages = queryUnReadMessages(userId);
        if (null == messages) {
            return new ArrayList<>();
        }
        return convert2Vo(messages);
    }

    /**
     * 全部消息已读
     *
     * @param userId 用户ID
     */
    public void readAllMessage(Long userId) {
        if(inboxStore!=null){inboxStore.transaction(()->{int changed=dao.inboxMarkAllOwnedRead(userId);if(changed>0)inboxStore.advance(Collections.singletonList(userId));return null;});return;}
        // 查询当前用户的全部消息
        List<Message> messages = queryUnReadMessages(userId);
        if (Assert.isEmpty(messages)) {
            return;
        }
        // 修改为全部已读
        List<Long> ids = messages.stream().map(Message::getId).collect(Collectors.toList());
        Message param = Message.builder().status(MessageStatus.READ.getCode()).build();
        updateObjByIds(ids, param);
    }

    /**
     * 将这个ID的消息数据修改为已读状态
     *
     * @param id
     * @return
     */
    public void readMessage(Long id) {
        Message param = Message.builder().id(id).status(MessageStatus.READ.getCode()).build();
        save(param);
    }

    /**
     * 发送消息
     *
     * @param from    来源用户
     * @param target  目标用户
     * @param title   标题
     * @param message 内容
     * @return 消息
     */
    public Message sendMessage(Long from, Long target, String title, String message) {
        Message obj = Message.builder().sendUserId(from).receiveUserId(target).title(title).message(message).status(MessageStatus.UNREAD.getCode()).build();
        return save(obj);
    }

    /**
     * 发送消息
     *
     * @param from    来源用户
     * @param target  目标用户
     * @param message 内容
     * @return 消息
     */
    public Message sendMessage(Long from, Long target, String message) {
        return sendMessage(from, target, "系统消息", message);
    }

    public void workOrderMessageRemind(String from, WorkOrder workOrder, String message) {
        Long target = workOrder.getUserId();
        boolean isToAdmin = false;
        if (Assert.isEmpty(from)) {
            return;
        }
        // 判断是不是管理员发的
        boolean fromIsAdmin = "admin".equals(from);
        if (!fromIsAdmin) {
            isToAdmin = true;
            from = "admin";
        }
        String basicValue = "1";
        String remindKey = StrUtil.join(":", workOrder.getId(), fromIsAdmin ? from : target, fromIsAdmin ? target : from);
        // 这里的key可以优化，key过长会影响性能，但是这样可读性强一点
        Boolean transitionExists = JedisUtil.exists(KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_TRANSITION_PREFIX + remindKey);
        Boolean exists = JedisUtil.exists(KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_PREFIX + remindKey);
        if (!transitionExists) {
            // 如果过期，发送消息
            if (!exists) {
                workOrderService.workOrderMessageRemind(workOrder, message, isToAdmin);
            }
            // 这里不管是否过期都重置过期时间
            JedisUtil.setStr(KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_TRANSITION_PREFIX + remindKey, basicValue, KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_TRANSITION_EXPIRE);
            JedisUtil.setStr(KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_PREFIX + remindKey, basicValue, KuoCaiConstants.WORK_ORDER_MESSAGE_REMIND_EXPIRE);
        }
    }

    public void deleteByUserId(Long userId) {
        Supplier<Void> cleanup=()->{List<Message> messages=new ArrayList<>(queryByObj(Message.builder().sendUserId(userId).build()));messages.addAll(queryByObj(Message.builder().receiveUserId(userId).build()));Set<Long> ids=messages.stream().map(Message::getId).collect(Collectors.toCollection(LinkedHashSet::new));if(!ids.isEmpty())deleteByIds(ids);return null;};
        if(inboxStore==null)cleanup.get();else inboxStore.transaction(cleanup);
    }
}
