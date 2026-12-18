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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;


/**
 * <p>
 * Runs a task when an access token expires, for example to remove the user
 * of the token or to close the connection that logged in with it. A task is
 * not cancelled: it checks itself if it still has something to do.
 * </p>
 */
class TokenExpiryMonitor
{
    // the caller completes its login before the task runs
    static final long MIN_DELAY_MS = 1000;

    interface Scheduler
    {
        void schedule(Runnable task, long delayMs);
    }

    // One timer thread for all the monitors. The OAuth module makes a new
    // authenticator at each start, and it has no stop step to end a thread.
    static final ScheduledThreadPoolExecutor TIMER = newTimer();

    final Scheduler scheduler;
    final Clock clock;
    final Logger log;


    TokenExpiryMonitor(Logger log)
    {
        this((task, delayMs) -> TIMER.schedule(task, delayMs, TimeUnit.MILLISECONDS), Clock.systemUTC(), log);
    }


    TokenExpiryMonitor(Scheduler scheduler, Clock clock, Logger log)
    {
        this.scheduler = scheduler;
        this.clock = clock;
        this.log = log;
    }


    static ScheduledThreadPoolExecutor newTimer()
    {
        return new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "oauth-token-expiry");
            thread.setDaemon(true);
            return thread;
        });
    }


    /**
     * Start the timer of a token
     * @param expiry expiry time of the token
     * @param onExpiry the task to run at the expiry time. It runs on the
     * timer thread, so it must not block
     */
    void runAtExpiry(Instant expiry, Runnable onExpiry)
    {
        var delayMs = Math.max(MIN_DELAY_MS, Duration.between(clock.instant(), expiry).toMillis());
        scheduler.schedule(() -> {
            try
            {
                onExpiry.run();
            }
            catch (RuntimeException e)
            {
                log.error("Error while running token expiry callback", e);
            }
        }, delayMs);
    }
}
