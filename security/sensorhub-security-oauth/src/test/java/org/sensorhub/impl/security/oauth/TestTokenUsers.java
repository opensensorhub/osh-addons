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
import static org.sensorhub.impl.security.oauth.TestUsers.localUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.sensorhub.api.security.ISecurityManager;
import org.slf4j.LoggerFactory;


/**
 * Tests the users that the authenticator adds to the user registry for a
 * token, and their removal when the token expires
 */
public class TestTokenUsers
{
    static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    // a timer that keeps the tasks, so the test runs them when it wants:
    // the tasks, and the delay of each one in seconds
    final List<Runnable> timers = new ArrayList<>();
    final List<Long> delays = new ArrayList<>();
    final TestUsers users = new TestUsers();
    final OAuthClientConfig config = new OAuthClientConfig();
    final OAuthAuthenticator auth = authenticator();


    OAuthAuthenticator authenticator()
    {
        config.userIdField = "preferred_username";
        var log = LoggerFactory.getLogger(TestTokenUsers.class);
        var authenticator = new OAuthAuthenticator(config, "http://localhost", false, users.securityManager(), log);
        authenticator.expiryMonitor = new TokenExpiryMonitor(this::schedule, Clock.fixed(NOW, ZoneOffset.UTC), log);
        return authenticator;
    }


    void schedule(Runnable task, long delayMs)
    {
        timers.add(task);
        delays.add(delayMs / 1000);
    }


    static OAuthUser user(String userID, String... roles)
    {
        return new OAuthUser(userID, List.of(roles));
    }


    @Test
    public void testTokenAddsUserUntilItsExpiry()
    {
        var alice = user("alice", "anon", "osh_operator");
        assertSame(alice, auth.addTokenUser(alice, NOW.plusSeconds(300)));
        assertSame(alice, users.get("alice"));
        assertEquals(List.of(300L), delays);

        // The modules look up the user after the login, for example the MQTT server at
        // subscribe and publish. So the user stays until the token expires.
        timers.get(0).run();
        assertTrue(users.isEmpty());

        // a new login adds the user again
        var again = user("alice", "anon", "osh_admin");
        assertSame(again, auth.addTokenUser(again, NOW.plusSeconds(600)));
        assertSame(again, users.get("alice"));
    }


    @Test
    public void testNewTokenUpdatesRoles()
    {
        auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(300));
        var viewer = user("alice", "anon", "osh_viewer");
        assertSame(viewer, auth.addTokenUser(viewer, NOW.plusSeconds(600)));
        assertEquals(List.of("anon", "osh_viewer"), List.copyOf(users.get("alice").getRoles()));

        assertEquals(List.of(300L, 600L), delays);

        // the timer of the first token does nothing: the user has a token that expires later
        timers.get(0).run();
        assertSame(viewer, users.get("alice"));

        timers.get(1).run();
        assertTrue(users.isEmpty());
    }


    @Test
    public void testUserStaysUntilItsLastTokenExpires()
    {
        // a connection that logged in with the first token still uses the user
        auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(600));
        var viewer = user("alice", "anon", "osh_viewer");
        auth.addTokenUser(viewer, NOW.plusSeconds(60));

        // the roles of the token that came last, the expiry time of the token that expires last
        assertSame(viewer, users.get("alice"));
        assertEquals(List.of(600L), delays);

        timers.get(0).run();
        assertTrue(users.isEmpty());
    }


    @Test
    public void testEachUserHasItsOwnTimer()
    {
        auth.addTokenUser(user("alice", "anon"), NOW.plusSeconds(60));
        auth.addTokenUser(user("bob", "anon"), NOW.plusSeconds(300));
        assertEquals(List.of(60L, 300L), delays);

        timers.get(0).run();
        assertFalse(users.containsKey("alice"));
        assertTrue(users.containsKey("bob"));
    }


    @Test
    public void testLocalUserKeepsItsRoles()
    {
        // a token must not change a user that the operator added to the node
        var local = localUser("alice", "secret", "osh_viewer");
        users.put("alice", local);
        assertSame(local, auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(300)));
        assertSame(local, users.get("alice"));

        // also if the user has no password
        var noPwd = localUser("bob", "", "osh_viewer");
        users.put("bob", noPwd);
        assertSame(noPwd, auth.addTokenUser(user("bob", "anon", "osh_admin"), NOW.plusSeconds(300)));
        assertSame(noPwd, users.get("bob"));

        // and it is not removed
        assertTrue(timers.isEmpty());
    }


    @Test
    public void testUserOfAnotherSourceIsNotRemoved()
    {
        // another module replaced the token user before the token expired
        auth.addTokenUser(user("bob", "anon", "osh_admin"), NOW.plusSeconds(300));
        var replaced = localUser("bob", "", "osh_viewer");
        users.put("bob", replaced);
        timers.get(0).run();
        assertSame(replaced, users.get("bob"));

        // a later token does not change this user
        assertSame(replaced, auth.addTokenUser(user("bob", "anon", "osh_admin"), NOW.plusSeconds(300)));
        assertSame(replaced, users.get("bob"));
        assertEquals(1, timers.size());
    }


    @Test
    public void testTokenForAnonymousIsRefused()
    {
        // requests without credentials get the anonymous user
        var token = user(ISecurityManager.ANONYMOUS_USER, "anon", "osh_admin");
        assertNull(auth.addTokenUser(token, NOW.plusSeconds(300)));
        assertTrue(users.isEmpty());

        var anon = localUser(ISecurityManager.ANONYMOUS_USER, "", "anon");
        users.put(ISecurityManager.ANONYMOUS_USER, anon);
        assertNull(auth.addTokenUser(token, NOW.plusSeconds(300)));
        assertSame(anon, users.get(ISecurityManager.ANONYMOUS_USER));
        assertTrue(timers.isEmpty());
    }


    @Test
    public void testUnknownUserWithAutoAddOff()
    {
        config.autoAddUser = false;
        assertNull(auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(300)));
        assertTrue(users.isEmpty());

        // a user that a login added before the setting was off is not a user of the node
        users.put("alice", user("alice", "anon", "osh_admin"));
        assertNull(auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(300)));

        // a user of the node logs in and keeps its roles
        var local = localUser("alice", "secret", "osh_viewer");
        users.put("alice", local);
        assertSame(local, auth.addTokenUser(user("alice", "anon", "osh_admin"), NOW.plusSeconds(300)));
        assertSame(local, users.get("alice"));
        assertTrue(timers.isEmpty());
    }


    @Test
    public void testNoUserWithoutAccessControl()
    {
        // no module looks up a user, so no user is added
        users.accessControl = false;
        var alice = user("alice", "anon", "osh_admin");
        assertSame(alice, auth.addTokenUser(alice, NOW.plusSeconds(300)));
        assertTrue(users.isEmpty());
        assertTrue(timers.isEmpty());
    }


    @Test
    public void testExpiryAfterTheUserRegistryStopped()
    {
        auth.addTokenUser(user("alice", "anon"), NOW.plusSeconds(60));
        auth.addTokenUser(user("bob", "anon"), NOW.plusSeconds(300));

        // the node stops: the user registry stops before the timers run
        users.stopped = true;
        timers.get(0).run();
        timers.get(1).run();

        // the timers gave no error, and changed nothing
        users.stopped = false;
        assertEquals(2, users.size());
    }


    @Test
    public void testUserStaysAfterTheOAuthModuleStartsAgain()
    {
        // a connection logged in with a token, then the OAuth module starts again.
        // It makes a new authenticator, and the timer of the first one still runs
        auth.addTokenUser(user("alice", "anon", "osh_operator"), NOW.plusSeconds(60));
        var newAuth = authenticator();

        // a new connection logs in with a token that expires later
        var later = user("alice", "anon", "osh_operator");
        assertSame(later, newAuth.addTokenUser(later, NOW.plusSeconds(600)));
        assertEquals(List.of(60L, 600L), delays);

        // the timer of the first authenticator does nothing: the user stays for the new connection
        timers.get(0).run();
        assertSame(later, users.get("alice"));

        timers.get(1).run();
        assertTrue(users.isEmpty());
    }


    @Test
    public void testTimerOfEarlierAuthenticatorStillRemovesUser()
    {
        // the OAuth module starts again, and no new token comes for the user
        auth.addTokenUser(user("alice", "anon"), NOW.plusSeconds(60));
        authenticator();
        timers.get(0).run();
        assertTrue(users.isEmpty());
    }


    @Test
    public void testHttpBearerTokenUserIsRemovedAtExpiry()
    {
        // each request has its bearer token, and replaces the user
        var first = user("alice", "anon", "osh_operator");
        auth.addHttpUser(first, NOW.plusSeconds(300));
        assertSame(first, users.get("alice"));

        var second = user("alice", "anon", "osh_operator");
        auth.addHttpUser(second, NOW.plusSeconds(300));
        assertSame(second, users.get("alice"));
        assertEquals(List.of(300L), delays);

        // a token for another module and a token of an HTTP request add the same user
        var mqtt = user("alice", "anon", "osh_viewer");
        assertSame(mqtt, auth.addTokenUser(mqtt, NOW.plusSeconds(900)));
        assertEquals(List.of(300L, 900L), delays);

        timers.get(0).run();
        assertSame(mqtt, users.get("alice"));
        timers.get(1).run();
        assertTrue(users.isEmpty());
    }


    @Test
    public void testBrowserLoginUserStays()
    {
        // a bearer token added the user, then the user logs in with a browser.
        // The session of the browser can be longer than a token.
        auth.addTokenUser(user("alice", "anon", "osh_operator"), NOW.plusSeconds(300));
        var browser = user("alice", "anon", "osh_admin");
        auth.addHttpUser(browser, null);
        assertSame(browser, users.get("alice"));

        // the timer of the token does nothing
        timers.get(0).run();
        assertSame(browser, users.get("alice"));

        // a token for another module does not change the user of the browser login
        assertSame(browser, auth.addTokenUser(user("alice", "anon", "osh_viewer"), NOW.plusSeconds(300)));
        assertSame(browser, users.get("alice"));

        // an HTTP request with a bearer token replaces the user, as each HTTP login does.
        // The user still stays
        var bearer = user("alice", "anon", "osh_viewer");
        auth.addHttpUser(bearer, NOW.plusSeconds(300));
        assertSame(bearer, users.get("alice"));
        assertEquals(1, timers.size());
    }


    @Test
    public void testHttpUserStaysIfTokensDidNotAddTheEarlierUser()
    {
        // the registry has a user of this ID that tokens did not add: the user
        // of the HTTP login has no timer, so the ID always has a user
        users.put("alice", localUser("alice", "secret", "osh_viewer"));
        var bearer = user("alice", "anon", "osh_admin");
        auth.addHttpUser(bearer, NOW.plusSeconds(300));
        assertEquals(Map.of("alice", bearer), users);
        assertTrue(timers.isEmpty());
    }
}
