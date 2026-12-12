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

import com.alipay.remoting.ConnectionEventProcessor;
import com.alipay.remoting.ConnectionEventType;
import com.alipay.remoting.exception.RemotingException;
import com.alipay.remoting.rpc.protocol.UserProcessor;
import com.iohao.game.action.skeleton.core.BarSkeleton;
import com.iohao.game.bolt.broker.core.common.IoGameGlobalConfig;
import com.iohao.game.bolt.broker.core.loadbalance.ElementSelector;
import com.iohao.game.bolt.broker.core.loadbalance.ElementSelectorFactory;
import lombok.Getter;
import lombok.Setter;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jctools.maps.NonBlockingHashMap;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 管理 bolt client ， 接收新的集群信息，并增减相关 bolt client
 *
 * <pre>
 *     BrokerClientItem 与游戏网关是 1:1 的关系，
 *     如果启动了 N 个网关，那么 BrokerClientManager 下的 BrokerClientItem 就会有 N 个。
 * </pre>
 *
 * @author 渔民小镇
 * @date 2022-05-14
 */
@Slf4j
@Getter
@Setter
@Accessors(chain = true)
public final class BrokerClientManager {
    /**
     * <pre>
     *     key : ip:port，broker 的地址。
     *     value : 与 broker 建立连接的 bolt client
     * </pre>
     */
    final Map<String, BrokerClientItem> brokerClientItemMap = new NonBlockingHashMap<>();
    /** 连接 broker （游戏网关） 的地址 */
    BrokerAddress brokerAddress;
    /** 连接事件 */
    Map<ConnectionEventType, Supplier<ConnectionEventProcessor>> connectionEventProcessorMap;
    /** 用户处理器 */
    List<Supplier<UserProcessor<?>>> processorList;
    /** 业务框架 */
    BarSkeleton barSkeleton;
    /** 元素选择器生产工厂 */
    ElementSelectorFactory<BrokerClientItem> elementSelectorFactory = ElementSelector::of;
    /** BrokerClientItem 元素选择器 */
    volatile ElementSelector<BrokerClientItem> elementSelector;
    /** 消息发送超时时间 */
    int timeoutMillis;
    BrokerClient brokerClient;

    volatile BrokerClientItem brokerClientItemWith;

    public void init() {
        this.elementSelector = elementSelectorFactory.createElementSelector(Collections.emptyList());

        this.register(this.brokerAddress.getAddress());
    }

    public void register(String address) {
        BrokerClientItem brokerClientItem = new BrokerClientItem(address)
                .setTimeoutMillis(this.timeoutMillis)
                .setBarSkeleton(this.barSkeleton)
                .setBrokerClient(this.brokerClient)
                .setAwareInject(this.brokerClient.getAwareInject());

        // 添加连接处理器
        connectionEventProcessorMap.forEach((type, valueSupplier) -> {
            var processor = valueSupplier.get();
            brokerClientItem.addConnectionEventProcessor(type, processor);
        });

        // 注册用户处理器
        processorList.stream()
                .map(Supplier::get)
                .forEach(brokerClientItem::registerUserProcessor);

        // 先记录待连接的节点，避免启动结束后把已断开的节点重新加入。
        register(brokerClientItem);
        brokerClientItem.startup();
    }

    public synchronized void register(BrokerClientItem brokerClientItem) {
        String address = brokerClientItem.getAddress();
        var previous = this.brokerClientItemMap.put(address, brokerClientItem);
        if (brokerClientItem.isLocal()) {
            brokerClientItemWith = brokerClientItem;
        } else if (previous != null && previous == brokerClientItemWith) {
            brokerClientItemWith = null;
        }
        // 生成负载对象
        this.resetSelector();
    }

    public void remove(String address) {
        var item = brokerClientItemMap.get(address);
        if (item != null) {
            remove(item);
        }
    }

    public void remove(BrokerClientItem brokerClientItem) {
        synchronized (brokerClientItem) {
            brokerClientItem.setConnection(null);
            removeItem(brokerClientItem);
        }
    }

    private synchronized void removeItem(BrokerClientItem item) {
        String address = item.getAddress();
        if (!brokerClientItemMap.remove(address, item)) {
            return;
        }
        if (brokerClientItemWith == item) {
            brokerClientItemWith = null;
        }
        if (IoGameGlobalConfig.openLog) {
            log.info("broker （游戏网关）的机器减少了 address : {}", address);
        }

        // 生成负载对象
        this.resetSelector();

        if (IoGameGlobalConfig.openLog) {
            Set<String> keySet = brokerClientItemMap.keySet();
            String message = "当前网关数量 : %s {}".formatted(this.brokerClientItemMap.size());
            log.info(message, keySet);
        }
    }

    private void resetSelector() {
        // 生成负载对象；注意，这个 List 是不支持序列化的
        List<BrokerClientItem> brokerClientItems = brokerClientItemMap.values()
                .stream()
                .filter(brokerClientItem -> brokerClientItem.getStatus() == BrokerClientItem.Status.ACTIVE)
                .toList();

        // 重置负载对象
        this.elementSelector = this.elementSelectorFactory.createElementSelector(brokerClientItems);
    }

    public int countActiveItem() {
        return (int) brokerClientItemMap.values()
                .stream()
                .filter(brokerClientItem -> brokerClientItem.getStatus() == BrokerClientItem.Status.ACTIVE)
                .count();
    }

    public int countItem() {
        return brokerClientItemMap.size();
    }

    public BrokerClientItem next() {
        var local = brokerClientItemWith;
        if (local != null && local.isAvailable()) {
            return local;
        }

        var selector = elementSelector;
        var item = selector == null ? null : selector.next();
        if (item == null || item.isAvailable()) {
            return item;
        }

        // 通道已关闭但 CLOSE 尚在排队时，尝试选择其余的网关。
        for (int i = 1, size = brokerClientItemMap.size(); i < size; i++) {
            item = selector.next();
            if (item == null || item.isAvailable()) {
                return item;
            }
        }
        return null;
    }

    BrokerClientItem requireNext() throws RemotingException {
        var item = next();
        if (item == null) {
            throw new RemotingException("没有可用的游戏网关");
        }
        return item;
    }

    public List<BrokerClientItem> listBrokerClientItem() {
        return new ArrayList<>(brokerClientItemMap.values());
    }

    public boolean contains(String address) {
        return this.brokerClientItemMap.containsKey(address);
    }

    public Set<String> keySet() {
        return new HashSet<>(this.brokerClientItemMap.keySet());
    }

    public void forEach(Consumer<BrokerClientItem> consumer) {
        this.brokerClientItemMap.values()
                .stream()
                .filter(brokerClientItem -> brokerClientItem.getStatus() == BrokerClientItem.Status.ACTIVE)
                .forEach(consumer);
    }
}
