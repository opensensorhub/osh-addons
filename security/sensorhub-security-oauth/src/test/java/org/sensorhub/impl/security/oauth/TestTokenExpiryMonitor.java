/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.

Copyright (C) 2026 GeoRobotix Innovative Research. All Rights Reserved.

******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.security.oauth;

import static org.junit.Assert.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.slf4j.LoggerFactory;


public class TestTokenExpiryMonitor
{
    static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    // a scheduler that keeps the tasks, so the test runs them when it wants
    final List<Runnable> tasks = new ArrayList<>();
    final List<Long> delays = new ArrayList<>();
    final List<String> expired = new ArrayList<>();
    final TokenExpiryMonitor monitor = new TokenExpiryMonitor(this::schedule,
        Clock.fixed(NOW, ZoneOffset.UTC), LoggerFactory.getLogger(TestTokenExpiryMonitor.class));


    void schedule(Runnable task, long delayMs)
    {
        tasks.add(task);
        delays.add(delayMs);
    }


    @Test
    public void testTaskRunsAtExpiry()
    {
        monitor.runAtExpiry(NOW.plusSeconds(300), () -> expired.add("conn1"));
        assertEquals(List.of(300_000L), delays);
        assertTrue(expired.isEmpty());

        tasks.get(0).run();
        assertEquals(List.of("conn1"), expired);
    }


    @Test
    public void testEachTokenHasItsOwnTimer()
    {
        monitor.runAtExpiry(NOW.plusSeconds(60), () -> expired.add("conn1"));
        monitor.runAtExpiry(NOW.plusSeconds(300), () -> expired.add("conn2"));
        assertEquals(List.of(60_000L, 300_000L), delays);

        tasks.get(1).run();
        assertEquals(List.of("conn2"), expired);
    }


    @Test
    public void testMinimumDelay()
    {
        // the token expires while the login is in progress
        monitor.runAtExpiry(NOW.plusMillis(10), () -> {});
        monitor.runAtExpiry(NOW.minusSeconds(1), () -> {});
        assertEquals(List.of(TokenExpiryMonitor.MIN_DELAY_MS, TokenExpiryMonitor.MIN_DELAY_MS), delays);
    }


    @Test
    public void testErrorInTaskDoesNotStopTheTimer()
    {
        monitor.runAtExpiry(NOW.plusSeconds(60), () -> { throw new IllegalStateException("test"); });
        monitor.runAtExpiry(NOW.plusSeconds(60), () -> expired.add("conn2"));
        tasks.get(0).run();
        tasks.get(1).run();
        assertEquals(List.of("conn2"), expired);
    }


    @Test
    public void testSharedTimerThread() throws Exception
    {
        // the timer thread of the node: a daemon thread, so it does not keep the node alive
        var ran = new CountDownLatch(1);
        var daemon = new boolean[1];
        var real = new TokenExpiryMonitor(LoggerFactory.getLogger(TestTokenExpiryMonitor.class));
        real.runAtExpiry(Instant.now().minusSeconds(1), () -> {
            daemon[0] = Thread.currentThread().isDaemon();
            ran.countDown();
        });
        assertTrue(ran.await(TokenExpiryMonitor.MIN_DELAY_MS + 5000, TimeUnit.MILLISECONDS));
        assertTrue(daemon[0]);
    }
}
