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
package com.iohao.game.bolt.broker.client.processor;

import com.alipay.remoting.AsyncContext;
import com.alipay.remoting.BizContext;
import com.alipay.remoting.Connection;
import com.alipay.remoting.ConnectionEventType;
import com.alipay.remoting.config.BoltServerOption;
import com.alipay.remoting.rpc.RpcServer;
import com.alipay.remoting.rpc.protocol.AsyncUserProcessor;
import com.iohao.game.action.skeleton.core.BarSkeleton;
import com.iohao.game.bolt.broker.client.processor.connection.CloseConnectEventClientProcessor;
import com.iohao.game.bolt.broker.client.processor.connection.ConnectEventClientProcessor;
import com.iohao.game.bolt.broker.core.client.BrokerAddress;
import com.iohao.game.bolt.broker.core.client.BrokerClient;
import com.iohao.game.bolt.broker.core.client.BrokerClientType;
import com.iohao.game.bolt.broker.core.common.IoGameGlobalConfig;
import com.iohao.game.bolt.broker.core.message.BrokerClientModuleMessage;
import com.iohao.game.bolt.broker.core.message.RequestBrokerClientModuleMessage;
import com.iohao.game.common.kit.concurrent.executor.ExecutorRegionKit;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;

public class BrokerClientRegistrationTest {
    private final LinkedBlockingQueue<Connection> connections = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<BrokerClientModuleMessage> registrations = new LinkedBlockingQueue<>();

    private RpcServer startBroker(int port) {
        var server = new RpcServer("127.0.0.1", port, true);
        // 重启时复用同一端口，等待旧服务释放监听套接字。
        server.option(BoltServerOption.SERVER_SYNC_STOP, true);
        server.addConnectionEventProcessor(ConnectionEventType.CONNECT, (address, conn) -> connections.add(conn));
        server.registerUserProcessor(new AsyncUserProcessor<BrokerClientModuleMessage>() {
            @Override
            public void handleRequest(BizContext ctx, AsyncContext async, BrokerClientModuleMessage message) {
                registrations.add(message);
            }

            @Override
            public String interest() {
                return BrokerClientModuleMessage.class.getName();
            }
        });
        server.startup();
        return server;
    }

    private void register(RpcServer server, BrokerClient client) throws Exception {
        var connection = connections.poll(10, TimeUnit.SECONDS);
        assertNotNull("未建立连接", connection);
        assertNull(client.getBrokerClientManager().next());
        server.oneway(connection, new RequestBrokerClientModuleMessage());
        var message = registrations.poll(5, TimeUnit.SECONDS);
        assertNotNull("网关未收到注册信息", message);
        assertEquals(client.getId(), message.getId());
        await(() -> client.getBrokerClientManager().next() != null);
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    public void registersAgainAfterBrokerRestart() throws Exception {
        var builder = BarSkeleton.newBuilder();
        builder.getSetting().setPrint(false);
        var close = new CloseConnectEventClientProcessor();
        var clientBuilder = BrokerClient.newBuilder()
                .appName("reconnect-test")
                .barSkeleton(builder.build())
                .brokerClientType(BrokerClientType.EXTERNAL)
                .addConnectionEventProcessor(ConnectionEventType.CONNECT, ConnectEventClientProcessor::new)
                .addConnectionEventProcessor(ConnectionEventType.CLOSE, () -> close)
                .registerUserProcessor(RequestBrokerClientModuleMessageClientProcessor::new);
        var server = startBroker(0);
        try {
            var client = clientBuilder.build(new BrokerAddress("127.0.0.1", server.port()));
            client.init();
            var manager = client.getBrokerClientManager();
            var item = manager.listBrokerClientItem().getFirst();
            try {
                register(server, client);
                var oldConnection = item.getConnection();
                int port = server.port();
                server.shutdown();
                await(() -> manager.countItem() == 0);
                assertNull(manager.next());

                server = startBroker(port);
                register(server, client);
                assertSame(item, manager.next());
                assertNotSame(oldConnection, item.getConnection());

                // 重放旧连接的 CLOSE，在同一队列中等待该事件处理完毕。
                var processed = new CountDownLatch(1);
                close.onEvent(item.getAddress(), oldConnection);
                ExecutorRegionKit.getSimpleThreadExecutor(IoGameGlobalConfig.InternalConfig.connectIndex)
                        .execute(processed::countDown);
                assertTrue(processed.await(5, TimeUnit.SECONDS));
                assertSame(item, manager.next());
            } finally {
                item.cancelRetry();
                item.getRpcClient().shutdown();
            }
        } finally {
            if (server.isStarted()) {
                server.shutdown();
            }
        }
    }
}
