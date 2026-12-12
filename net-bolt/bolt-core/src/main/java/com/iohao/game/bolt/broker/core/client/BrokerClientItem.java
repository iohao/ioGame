/*
 * ioGame
 * Copyright (C) 2021 - present  渔民小镇 （262610965@qq.com、luoyizhu@gmail.com） . All Rights Reserved.
 * # iohao.com . 渔民小镇
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.iohao.game.bolt.broker.core.client;

import com.alipay.remoting.Connection;
import com.alipay.remoting.ConnectionEventProcessor;
import com.alipay.remoting.ConnectionEventType;
import com.alipay.remoting.config.BoltClientOption;
import com.alipay.remoting.exception.RemotingException;
import com.alipay.remoting.rpc.RpcClient;
import com.alipay.remoting.rpc.protocol.UserProcessor;
import com.iohao.game.action.skeleton.core.BarSkeleton;
import com.iohao.game.action.skeleton.core.SkeletonAttr;
import com.iohao.game.action.skeleton.core.commumication.CommunicationAggregationContext;
import com.iohao.game.action.skeleton.core.exception.ActionErrorEnum;
import com.iohao.game.action.skeleton.protocol.RequestMessage;
import com.iohao.game.action.skeleton.protocol.ResponseMessage;
import com.iohao.game.action.skeleton.protocol.collect.RequestCollectMessage;
import com.iohao.game.action.skeleton.protocol.collect.ResponseCollectMessage;
import com.iohao.game.action.skeleton.protocol.external.RequestCollectExternalMessage;
import com.iohao.game.action.skeleton.protocol.external.ResponseCollectExternalMessage;
import com.iohao.game.action.skeleton.pulse.Pulses;
import com.iohao.game.action.skeleton.pulse.core.consumer.PulseConsumers;
import com.iohao.game.action.skeleton.pulse.core.producer.PulseProducers;
import com.iohao.game.action.skeleton.toy.IoGameBanner;
import com.iohao.game.bolt.broker.core.aware.*;
import com.iohao.game.bolt.broker.core.common.IoGameGlobalConfig;
import com.iohao.game.bolt.broker.core.message.BrokerClientItemConnectMessage;
import com.iohao.game.bolt.broker.core.message.InnerModuleMessage;
import com.iohao.game.bolt.broker.core.message.InnerModuleVoidMessage;
import com.iohao.game.common.kit.CollKit;
import com.iohao.game.common.kit.concurrent.timer.delay.DelayTaskKit;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import lombok.experimental.FieldDefaults;
import lombok.extern.slf4j.Slf4j;

import java.io.Serializable;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 客户连接项
 * <pre>
 *     与游戏网关是 1:1 的关系
 * </pre>
 *
 * @author 渔民小镇
 * @date 2022-05-14
 */
@Slf4j
@Getter
@Setter
@Accessors(chain = true)
@FieldDefaults(level = AccessLevel.PRIVATE)
public class BrokerClientItem implements CommunicationAggregationContext, AwareInject {
    public enum Status {
        /** 活跃 */
        ACTIVE,
        /** 断开：与网关断开了 */
        DISCONNECT;
    }

    final RpcClient rpcClient;
    /** 广播 */
    final Broadcast broadcast = new Broadcast(this);

    /** 与 broker 通信的连接 */
    volatile Connection connection;
    /** ip:port */
    String address;
    /** 消息发送超时时间 */
    int timeoutMillis = IoGameGlobalConfig.timeoutMillis;
    /** 业务框架 */
    BarSkeleton barSkeleton;
    /** broker 的 client */
    BrokerClient brokerClient;

    volatile Status status = Status.DISCONNECT;
    /** aware 注入扩展 */
    AwareInject awareInject;
    int brokerServerWithNo;

    /** 重试任务的唯一标识（实例级别） */
    private final String retryTaskId;
    /** 最大重试次数,默认0不重试,-1无限重试 */
    private int maxRetryCount = IoGameGlobalConfig.maxRetryCount;
    /** 重试间隔（毫秒） 默认30秒*/
    private long retryDelayMillis = IoGameGlobalConfig.retryDelayMillis;
    /** 当前重试次数 */
    private volatile int retryCount;
    /** 是否正在重试中（防止并发触发） */
    private final AtomicBoolean isRetrying = new AtomicBoolean(false);

    public BrokerClientItem(String address) {
        this(address, new RpcClient());
    }

    BrokerClientItem(String address, RpcClient rpcClient) {
        this.address = address;
        // 使用 address + 实例哈希码 作为唯一标识，确保多实例不冲突
        this.retryTaskId = "broker_reconnect_" + address + "_" + System.identityHashCode(this);
        this.rpcClient = rpcClient;
        // 重连选项
        rpcClient.option(BoltClientOption.CONN_RECONNECT_SWITCH, true);
        rpcClient.option(BoltClientOption.CONN_MONITOR_SWITCH, true);
    }

    boolean isLocal() {
        return status == Status.ACTIVE && brokerServerWithNo != 0 && brokerServerWithNo == brokerClient.getWithNo();
    }

    boolean isAvailable() {
        return availableConnection() != null;
    }

    private Connection availableConnection() {
        var current = connection;
        return current != null && status == Status.ACTIVE && current.isFine() ? current : null;
    }

    private Connection activeConnection() throws RemotingException {
        var current = availableConnection();
        if (current == null) {
            throw new RemotingException("游戏网关不可用: " + address);
        }
        return current;
    }

    public Object invokeSync(final Object request, final int timeoutMillis) throws RemotingException, InterruptedException {
        return rpcClient.invokeSync(activeConnection(), request, timeoutMillis);
    }

    public Object invokeSync(final Object request) throws RemotingException, InterruptedException {
        return invokeSync(request, timeoutMillis);
    }

    public void oneway(final Object request) throws RemotingException {
        this.rpcClient.oneway(activeConnection(), request);
    }

    void invokeWithCallback(Object request) throws RemotingException {
        this.rpcClient.invokeWithCallback(activeConnection(), request, null, timeoutMillis);
    }

    @Override
    public void broadcast(ResponseMessage responseMessage, Collection<Long> userIdList) {

        if (CollKit.isEmpty(userIdList)) {
            log.warn("广播无效 userIdList : {}", userIdList);
            return;
        }

        this.broadcast.broadcast(responseMessage, userIdList);
    }

    @Override
    public void broadcast(ResponseMessage responseMessage, long userId) {
        this.broadcast.broadcast(responseMessage, userId);
    }

    @Override
    public void broadcast(ResponseMessage responseMessage) {
        this.broadcast.broadcast(responseMessage);
    }

    @Override
    public void broadcastOrder(ResponseMessage responseMessage, Collection<Long> userIdList) {
        this.broadcast.broadcastOrder(responseMessage, userIdList);
    }

    @Override
    public void broadcastOrder(ResponseMessage responseMessage, long userId) {
        this.broadcast.broadcastOrder(responseMessage, userId);
    }

    @Override
    public void broadcastOrder(ResponseMessage responseMessage) {
        this.broadcast.broadcastOrder(responseMessage);
    }

    @Override
    public ResponseMessage invokeModuleMessage(RequestMessage requestMessage) {
        try {
            InnerModuleMessage moduleMessage = new InnerModuleMessage();
            moduleMessage.setRequestMessage(requestMessage);
            return (ResponseMessage) this.invokeSync(moduleMessage);
        } catch (RemotingException | InterruptedException e) {
            log.error(e.getMessage(), e);
            var responseMessage = requestMessage.createResponseMessage();
            responseMessage.setResponseStatus(ActionErrorEnum.systemOtherErrCode.getCode());
            responseMessage.setValidatorMsg(e.getMessage());
            return responseMessage;
        }
    }

    @Override
    public void invokeModuleVoidMessage(RequestMessage requestMessage) {
        try {
            InnerModuleVoidMessage moduleVoidMessage = new InnerModuleVoidMessage();
            moduleVoidMessage.setRequestMessage(requestMessage);
            this.oneway(moduleVoidMessage);
        } catch (RemotingException e) {
            log.error(e.getMessage(), e);
        }
    }

    @Override
    public ResponseCollectMessage invokeModuleCollectMessage(RequestMessage requestMessage) {

        RequestCollectMessage requestCollectMessage = new RequestCollectMessage()
                .setRequestMessage(requestMessage);

        try {
            return (ResponseCollectMessage) this.invokeSync(requestCollectMessage);
        } catch (RemotingException | InterruptedException e) {
            log.error(e.getMessage(), e);
            ResponseCollectMessage responseCollectMessage = new ResponseCollectMessage();
            responseCollectMessage.setStatusCode(ActionErrorEnum.systemOtherErrCode.getCode());
            responseCollectMessage.setStatusMes(e.getMessage());
            responseCollectMessage.setMessageList(Collections.emptyList());

            return responseCollectMessage;
        }
    }

    @Override
    public ResponseCollectExternalMessage invokeExternalModuleCollectMessage(int bizCode, Serializable data) {
        RequestCollectExternalMessage request = new RequestCollectExternalMessage()
                .setBizCode(bizCode)
                .setData(data);

        return this.invokeExternalModuleCollectMessage(request);
    }

    @Override
    public ResponseCollectExternalMessage invokeExternalModuleCollectMessage(RequestCollectExternalMessage request) {
        try {
            return (ResponseCollectExternalMessage) this.invokeSync(request);
        } catch (RemotingException | InterruptedException e) {
            log.error(e.getMessage(), e);
        }

        /*
         * 给一个空对象，这样调用端可以减少一些 null 判断。
         * 而且正常情况下，也走不到这里。
         */
        return new ResponseCollectExternalMessage();
    }

    @Override
    public void invokeOneway(Object message) {
        this.internalOneway(message);
    }

    void addConnectionEventProcessor(ConnectionEventType type, ConnectionEventProcessor processor) {

        aware(processor);

        this.rpcClient.addConnectionEventProcessor(type, processor);
    }

    void registerUserProcessor(UserProcessor<?> processor) {

        aware(processor);

        this.rpcClient.registerUserProcessor(processor);
    }

    @Override
    public void aware(Object obj) {
        /*
         * 目前 aware 系列由框架提供，
         * 虽然这里可以开放给开发者来控制，但目前暂时不考虑开放
         */
        if (Objects.nonNull(this.awareInject)) {
            this.awareInject.aware(obj);
        }

        AwareKit.aware(obj);

        if (obj instanceof BrokerClientItemAware aware) {
            aware.setBrokerClientItem(this);
        }

        if (obj instanceof BrokerClientAware aware) {
            aware.setBrokerClient(this.brokerClient);
        }

        if (obj instanceof PulseConsumerAware aware) {
            Pulses pulses = this.barSkeleton.option(SkeletonAttr.pulses);
            PulseConsumers pulseConsumers = pulses.getPulseConsumers();
            aware.setPulseConsumers(pulseConsumers);
        }

        if (obj instanceof PulseProducerAware aware) {
            Pulses pulses = this.barSkeleton.option(SkeletonAttr.pulses);
            PulseProducers pulseProducers = pulses.getPulseProducers();
            aware.setPulseProducers(pulseProducers);
        }
    }

    private void internalOneway(Object responseObject) {
        try {
            oneway(responseObject);
        } catch (RemotingException e) {
            log.error(e.getMessage(), e);
        }
    }

    /**
     * CONNECT 事件与网关的模块请求可能乱序到达。同一连接只初始化一次。
     */
    public synchronized BrokerClientItem setConnection(Connection connection) {
        if (connection == null || this.connection != connection) {
            this.status = Status.DISCONNECT;
            this.connection = connection;
            this.brokerServerWithNo = 0;
            cancelRetry();
        }
        return this;
    }

    /**
     * 在发来模块请求的连接上注册。只有模块信息发送成功后才允许选择该节点。
     *
     * @return true 已注册，false 当前连接不可用或发送失败
     */
    public synchronized boolean registerToBroker() {
        if (connection == null || !connection.isFine()) {
            return false;
        }
        if (status == Status.ACTIVE) {
            return true;
        }

        try {
            rpcClient.oneway(connection, brokerClient.getBrokerClientModuleMessage());
        } catch (RemotingException | RuntimeException e) {
            scheduleRetry(e);
            return false;
        }

        cancelRetry();
        retryCount = 0;
        status = Status.ACTIVE;
        brokerClient.getBrokerClientManager().register(this);
        barSkeleton.getRunners().onStartAfter();
        IoGameBanner.me().countDown();
        log.info("逻辑服注册网关成功: {}", address);
        return true;
    }

    /** 启动客户端，首次连接失败时按配置重试。 */
    public void startup() {
        rpcClient.startup();
        tryConnect();
    }

    private void tryConnect() {
        if (connection != null || !isRetrying.compareAndSet(false, true)) {
            return;
        }

        // 仅触发建连。首次连接和 Bolt 自动重连均由网关请求模块信息。
        try {
            rpcClient.oneway(address, new BrokerClientItemConnectMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("连接网关被中断: {}", address, e);
        } catch (RemotingException | RuntimeException e) {
            synchronized (this) {
                if (connection == null) {
                    scheduleRetry(e);
                }
            }
        } finally {
            isRetrying.set(false);
        }
    }

    private void scheduleRetry(Exception error) {
        if (maxRetryCount != -1 && retryCount >= maxRetryCount) {
            log.error("网关重试次数已达上限 ({}): {}", maxRetryCount, address, error);
            return;
        }

        retryCount++;
        log.warn("网关{}失败: {}, {} 毫秒后第 {} 次重试: {}",
                connection == null ? "连接" : "注册", address, retryDelayMillis, retryCount, error.getMessage());
        Connection expected = connection;
        DelayTaskKit.of(retryTaskId, () -> retry(expected)).plusTimeMillis(retryDelayMillis).task();
    }

    private void retry(Connection expected) {
        if (expected == null) {
            tryConnect();
            return;
        }
        // 连接已被替换时，不能拿新连接重放旧连接的注册任务。
        synchronized (this) {
            if (connection == expected) {
                registerToBroker();
            }
        }
    }

    /** 取消重试任务（可在应用关闭时调用）。 */
    public synchronized void cancelRetry() {
        if (retryCount > 0) {
            DelayTaskKit.cancel(retryTaskId);
        }
    }
}
