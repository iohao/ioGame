package com.iohao.game.bolt.broker.cluster;

import com.iohao.game.common.kit.NetworkKit;
import io.scalecube.cluster.Cluster;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class BrokerClusterManagerTest {
    @Test
    public void discoversBrokerThroughSeedAddress() throws Exception {
        var discovered = new CountDownLatch(1);
        var seed = new BrokerClusterManager()
                .setBrokerId("seed")
                .setPort(10200)
                .setGossipListenPort(freePort())
                .setSeedAddress(List.of())
                .setClusterMessageListener(message -> {
                    if (message.count() == 2) {
                        discovered.countDown();
                    }
                });
        var peer = new BrokerClusterManager();
        try {
            seed.start();
            peer.setBrokerId("peer")
                    .setPort(10201)
                    .setGossipListenPort(freePort())
                    .setSeedAddress(List.of(seed.getCluster().address()))
                    .start();

            assertTrue("等待集群发现新节点超时", discovered.await(15, TimeUnit.SECONDS));
            String address = peer.getCluster().address();
            Broker broker = seed.getMessageHandler().brokers.get(address);
            assertNotNull(broker);
            assertEquals("peer", broker.getId());
            assertEquals(NetworkKit.LOCAL_IP, broker.getIp());
            assertEquals(address, broker.getClusterAddress());
            assertEquals(NetworkKit.LOCAL_IP + ":10201", broker.getBrokerAddress());
        } finally {
            var clusters = List.of(peer, seed).stream()
                    .map(BrokerClusterManager::getCluster)
                    .filter(Objects::nonNull)
                    .toList();
            clusters.forEach(Cluster::shutdown);
            clusters.forEach(cluster -> cluster.onShutdown().block(Duration.ofSeconds(10)));
        }
    }

    private int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
