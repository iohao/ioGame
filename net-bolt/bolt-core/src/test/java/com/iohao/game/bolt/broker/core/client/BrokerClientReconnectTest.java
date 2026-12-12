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
import com.alipay.remoting.exception.RemotingException;
import com.alipay.remoting.rpc.RpcClient;
import com.iohao.game.action.skeleton.core.BarSkeleton;
import com.iohao.game.bolt.broker.core.message.BrokerClientItemConnectMessage;
import com.iohao.game.bolt.broker.core.message.BrokerClientModuleMessage;
import com.iohao.game.common.kit.concurrent.timer.delay.DelayTaskKit;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class BrokerClientReconnectTest {
    private final BrokerClientManager manager = new BrokerClientManager();
    private final BrokerClient client = new BrokerClient();
    private final TestRpcClient rpc = new TestRpcClient();
    private final List<EmbeddedChannel> channels = new ArrayList<>();
    private BrokerClientItem item;

    @Before
    public void init() {
        var builder = BarSkeleton.newBuilder();
        builder.getSetting().setPrint(false);
        client.setBarSkeleton(builder.build())
                .setBrokerClientModuleMessage(new BrokerClientModuleMessage())
                .setBrokerClientManager(manager);
        item = newItem("localhost:10200");
    }

    private BrokerClientItem newItem(String address) {
        var node = new BrokerClientItem(address, rpc)
                .setBrokerClient(client)
                .setBarSkeleton(client.getBarSkeleton())
                .setRetryDelayMillis(60000);
        manager.register(node);
        return node;
    }

    private Connection connect(BrokerClientItem node) {
        var channel = new EmbeddedChannel();
        channels.add(channel);
        var connection = new Connection(channel);
        node.setConnection(connection);
        return connection;
    }

    @After
    public void cleanUp() {
        item.cancelRetry();
        channels.forEach(EmbeddedChannel::finishAndReleaseAll);
    }

    private void runRetry() {
        var task = DelayTaskKit.optional(item.getRetryTaskId()).orElseThrow();
        task.cancel();
        task.getTaskListener().onUpdate();
    }

    @Test
    public void lateBrokerDoesNotBecomeActiveUntilRegistered() {
        item.setMaxRetryCount(2);
        rpc.failHandshake = true;
        item.startup();
        assertEquals(1, item.getRetryCount());
        rpc.failHandshake = false;
        runRetry();
        assertEquals(2, rpc.handshakes);
        assertNull(manager.next());
        assertEquals(0, rpc.registrations);

        connect(item);
        assertTrue(item.registerToBroker());
        assertTrue(item.registerToBroker());
        assertEquals(1, rpc.registrations);
        assertSame(item, manager.next());
        assertEquals(0, item.getRetryCount());
    }

    @Test
    public void registrationRetriesOnSameConnectionWithoutAnotherHandshake() {
        item.setMaxRetryCount(-1);
        var connection = connect(item);
        rpc.failRegistration = true;
        assertFalse(item.registerToBroker());
        runRetry();
        runRetry();
        assertEquals(3, item.getRetryCount());
        assertEquals(0, manager.countActiveItem());
        assertNull(manager.next());

        rpc.failRegistration = false;
        runRetry();
        assertSame(connection, rpc.lastConnection);
        assertEquals(0, rpc.handshakes);
        assertEquals(4, rpc.registrations);
        assertEquals(0, item.getRetryCount());
        assertSame(item, manager.next());
        assertTrue(DelayTaskKit.optional(item.getRetryTaskId()).isEmpty());
    }

    @Test
    public void respectsDisabledAndLimitedRetries() {
        item.setMaxRetryCount(0);
        connect(item);
        rpc.failRegistration = true;
        assertFalse(item.registerToBroker());
        assertTrue(DelayTaskKit.optional(item.getRetryTaskId()).isEmpty());

        item.setMaxRetryCount(1);
        assertFalse(item.registerToBroker());
        runRetry();
        assertEquals(1, item.getRetryCount());
        assertTrue(DelayTaskKit.optional(item.getRetryTaskId()).isEmpty());
        assertNull(manager.next());
    }

    @Test
    public void disconnectCancelsPendingRegistrationAndIgnoresOldCallback() {
        item.setMaxRetryCount(1);
        connect(item);
        rpc.failRegistration = true;
        assertFalse(item.registerToBroker());
        var task = DelayTaskKit.optional(item.getRetryTaskId()).orElseThrow();
        manager.remove(item);
        assertFalse(task.isActive());
        connect(item);
        rpc.failRegistration = false;
        task.getTaskListener().onUpdate();
        assertNull(manager.next());
        assertTrue(item.registerToBroker());
        assertSame(item, manager.next());
        assertEquals(2, rpc.registrations);
    }

    @Test
    public void unavailableBeforeInitialization() {
        var uninitialized = new BrokerClient();
        assertThrows(RemotingException.class, () -> uninitialized.oneway("request"));
        assertThrows(IllegalStateException.class, uninitialized::getCommunicationAggregationContext);
    }

    @Test
    public void disconnectFallsBackToOtherBrokerAndRebuildsLocalPreference() {
        client.setWithNo(42);
        var other = newItem("localhost:10201");
        connect(other);
        assertTrue(other.registerToBroker());
        for (int i = 0; i < 3; i++) {
            connect(item);
            item.setBrokerServerWithNo(42);
            assertTrue(item.registerToBroker());
            assertSame(item, manager.next());
            assertEquals(2, manager.countActiveItem());
            item.getConnection().getChannel().close();
            assertSame(other, manager.next());
            assertSame(other, manager.next());
            manager.remove(item);
            assertNull(manager.getBrokerClientItemWith());
            assertSame(other, manager.next());
            assertThrows(RemotingException.class, () -> item.oneway("closed"));
        }
        manager.remove(other.getAddress());
        assertNull(manager.next());
        assertThrows(RemotingException.class, () -> client.oneway("request"));
        assertThrows(RemotingException.class, () -> client.invokeSync("request"));
        assertThrows(RemotingException.class, () -> client.invokeWithCallback("request"));
        assertThrows(IllegalStateException.class, client::getInvokeExternalModuleContext);
        client.sendResponse("response");
    }

    private static class TestRpcClient extends RpcClient {
        boolean failHandshake;
        boolean failRegistration;
        int handshakes;
        int registrations;
        Connection lastConnection;

        @Override
        public void startup() {
        }

        @Override
        public void oneway(String address, Object request) throws RemotingException {
            assertTrue(request instanceof BrokerClientItemConnectMessage);
            handshakes++;
            if (failHandshake) {
                throw new RemotingException("broker not started");
            }
        }

        @Override
        public void oneway(Connection connection, Object request) throws RemotingException {
            assertTrue(request instanceof BrokerClientModuleMessage);
            registrations++;
            lastConnection = connection;
            if (failRegistration) {
                throw new RemotingException("module send failed");
            }
        }
    }
}
