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
package com.iohao.game.widget.light.room;

import org.junit.Test;

import static org.junit.Assert.*;

public class RoomTest {
    @Test
    public void emptyRobotOnlyDependsOnRobots() {
        var room = new SimpleRoom();
        room.setSpaceSize(2);
        assertTrue(room.isEmptyRobot());

        var human = new SimplePlayer();
        human.setUserId(1);
        human.setSeat(room.getEmptySeatNo());
        room.addPlayer(human);
        assertTrue(room.isEmptyRobot());
        assertSame(human, room.getPlayerBySeat(0));
        assertEquals(1, room.getEmptySeatNo());

        var robot = new SimplePlayer();
        robot.setUserId(2);
        robot.setRobot(true);
        robot.setSeat(room.getEmptySeatNo());
        room.addPlayer(robot);
        assertFalse(room.isEmptyRobot());

        room.removePlayer(human);
        assertFalse(room.isEmptyRobot());
        room.removePlayer(robot);
        assertTrue(room.isEmptyRobot());
    }
}
