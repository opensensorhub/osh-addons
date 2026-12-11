/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.

Copyright (C) 2026 GeoRobotix Innovative Research. All Rights Reserved.

******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.service.hivemq;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.ITokenValidator;
import org.sensorhub.impl.security.BasicSecurityRealmConfig.UserConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class TestOshAuthenticator
{
    static final String PASSWORD = "secret";
    static final String TOKEN_PREFIX = "token-of-";

    static final Logger LOG = LoggerFactory.getLogger(TestOshAuthenticator.class);

    final List<String> passwordChecks = new ArrayList<>();
    final List<String> tokenChecks = new ArrayList<>();

    // the expiry tasks that the server gave to the OAuth module with the tokens
    // that it accepted, and the users whose task ran
    final List<Runnable> oauthTasks = new ArrayList<>();
    final List<String> closedConnections = new ArrayList<>();

    // false: the user of a valid token is not an OSH user (autoAddUser of the OAuth module is off)
    boolean tokenUserKnown = true;

    // The token check of the OAuth module, replaced by a stub: the token is opaque, and
    // the stub accepts token(userID) only. The OAuth module tests the real token check
    // (TestBearerTokenCheck) and the users of the tokens (TestTokenUsers)
    final ITokenValidator validator = (token, onExpiry) -> {
        tokenChecks.add(token);
        if (!tokenUserKnown || !token.startsWith(TOKEN_PREFIX))
            return null;
        // the OAuth module keeps the expiry task of a token that it accepts:
        // the test runs the tasks when it wants
        oauthTasks.add(onExpiry);
        var user = new UserConfig();
        user.userID = token.substring(TOKEN_PREFIX.length());
        return user;
    };


    static TokenAuthConfig tokenConfig()
    {
        var config = new TokenAuthConfig();
        config.enabled = true;
        return config;
    }


    /* token login on, and the operator also allows password login */
    static TokenAuthConfig mixedConfig()
    {
        var config = tokenConfig();
        config.allowPasswordLogin = true;
        return config;
    }


    /* authenticator without a security manager: access control on, one user with a password.
       The token validator is the stub, or none if the node has no started OAuth module */
    class TestAuthenticator extends OshAuthenticator
    {
        boolean accessControl = true;

        TestAuthenticator(MqttServerConfig config, boolean oauthModule)
        {
            this(config, oauthModule ? validator : null);
        }

        TestAuthenticator(MqttServerConfig config, ITokenValidator tokenValidator)
        {
            super(null, config, () -> tokenValidator, LOG);
        }

        @Override
        boolean isAccessControlEnabled()
        {
            return accessControl;
        }

        @Override
        boolean checkPassword(String userID, char[] pwd)
        {
            passwordChecks.add(userID);
            return PASSWORD.equals(new String(pwd));
        }

        /* the user of the login, or null if refused */
        String user(String userID, String pwd)
        {
            return authenticate(userID, pwd, () -> closedConnections.add("connection of " + userID));
        }
    }


    TestAuthenticator authenticator(TokenAuthConfig tokenConfig, boolean requireAuth)
    {
        return authenticator(tokenConfig, requireAuth, true);
    }


    TestAuthenticator authenticator(TokenAuthConfig tokenConfig, boolean requireAuth, boolean oauthModule)
    {
        var config = new MqttServerConfig();
        config.requireAuth = requireAuth;
        config.tokenAuth = tokenConfig;
        return new TestAuthenticator(config, oauthModule);
    }


    TestAuthenticator authenticator()
    {
        return authenticator(tokenConfig(), true);
    }


    /* a token that the stub accepts for this user */
    static String token(String userID)
    {
        return TOKEN_PREFIX + userID;
    }


    @Test
    public void testValidToken()
    {
        assertEquals("alice", authenticator().user("alice", token("alice")));
        assertTrue(passwordChecks.isEmpty());
    }


    @Test
    public void testTokenConnectionClosesAtTokenExpiry()
    {
        // the server gives the OAuth module the task that closes the connection
        var auth = authenticator(mixedConfig(), true);
        assertEquals("alice", auth.user("alice", token("alice")));
        assertEquals(1, oauthTasks.size());
        assertTrue(closedConnections.isEmpty());

        // the OAuth module runs the task at the expiry time
        oauthTasks.get(0).run();
        assertEquals(List.of("connection of alice"), closedConnections);

        // a password login has no token that expires
        assertEquals("alice", auth.user("alice", PASSWORD));
        assertEquals(1, oauthTasks.size());
    }


    @Test
    public void testTokenUserNotAnOshUser()
    {
        // the token is valid, but the OAuth module gives no OSH user for it
        // (its autoAddUser setting is off and the user is not in OSH)
        tokenUserKnown = false;
        assertNull(authenticator().user("alice", token("alice")));
        assertNull(authenticator(mixedConfig(), true).user("alice", token("alice")));
        assertTrue(oauthTasks.isEmpty());
    }


    @Test
    public void testUsernameNotEqualToClaim()
    {
        assertNull(authenticator().user("bob", token("alice")));
    }


    @Test
    public void testTokenOfAnotherUserIsNotTriedAsPassword()
    {
        // the OAuth module accepts the token, so this is a token login: no other check follows
        assertNull(authenticator().user("bob", token("alice")));
        assertNull(authenticator(mixedConfig(), true).user("bob", token("alice")));
        assertTrue(passwordChecks.isEmpty());
    }


    @Test
    public void testTokenCheckIsFirst()
    {
        // the server asks the OAuth module for each password: it does not look into it
        var auth = authenticator(mixedConfig(), true);
        assertEquals("alice", auth.user("alice", token("alice")));
        assertEquals("alice", auth.user("alice", PASSWORD));
        assertEquals(2, tokenChecks.size());
        assertEquals(PASSWORD, tokenChecks.get(1));

        // the password check follows only if the OAuth module did not accept the password as a token
        assertEquals(List.of("alice"), passwordChecks);

        // an empty password is not sent to the OAuth module
        assertNull(auth.user("alice", ""));
        assertEquals(2, tokenChecks.size());
    }


    @Test
    public void testRefusedTokenWithPasswordsAllowed()
    {
        // a token that the OAuth module refuses is then a password as any other: a wrong one
        var auth = authenticator(mixedConfig(), true);
        assertNull(auth.user("alice", "refused-token"));
        assertEquals(List.of("alice"), passwordChecks);
    }


    @Test
    public void testTokenOnlyRefusesPassword()
    {
        // token login on: a correct password is refused, and it is not checked
        assertNull(authenticator().user("alice", PASSWORD));
        assertNull(authenticator(tokenConfig(), false).user("alice", PASSWORD));
        assertTrue(passwordChecks.isEmpty());
    }


    @Test
    public void testTokenOnlyRefusesLocalUserPassword()
    {
        // a user of the OSH config must also use a token
        var auth = authenticator();
        assertNull(auth.user("alice", PASSWORD));
        assertEquals("alice", auth.user("alice", token("alice")));
    }


    @Test
    public void testTokenOnlyKeepsRequireAuth()
    {
        // requireAuth alone controls a CONNECT without a user name
        assertEquals(ISecurityManager.ANONYMOUS_USER, authenticator(tokenConfig(), false).user(null, ""));
        assertNull(authenticator(tokenConfig(), true).user(null, ""));

        // a user name without a valid token does not become anonymous
        assertNull(authenticator(tokenConfig(), false).user("alice", ""));
        assertNull(authenticator(tokenConfig(), false).user("alice", PASSWORD));
    }


    @Test
    public void testTokenOnlyWithoutAccessControl()
    {
        var auth = authenticator(tokenConfig(), false);
        auth.accessControl = false;
        assertNull(auth.user("alice", PASSWORD));
        assertEquals("alice", auth.user("alice", token("alice")));
    }


    @Test
    public void testInvalidTokenSettingsDoNotAllowPasswords()
    {
        // token login is on but no OAuth module checks tokens (it stopped after the
        // MQTT server started): the server refuses all users, it does not go back to passwords
        var auth = authenticator(tokenConfig(), true, false);
        assertNull(auth.user("alice", PASSWORD));
        assertNull(auth.user("alice", token("alice")));
        assertNull(auth.user(null, ""));
        assertTrue(passwordChecks.isEmpty());

        // with password login allowed, passwords work
        assertEquals("alice", authenticator(mixedConfig(), true, false).user("alice", PASSWORD));
    }


    @Test
    public void testNodeWithoutOAuthModule()
    {
        // the token check of the server itself, on a node that cannot check tokens
        var config = new MqttServerConfig();
        config.tokenAuth = mixedConfig();
        var noModule = new OshAuthenticator(null, config, () -> null, LOG);
        assertNull(noModule.checkToken(token("alice"), () -> {}));

        // each password login also goes to the token check: the log has the cause one time only
        assertTrue(noModule.tokenCheckProblemLogged.get());
    }


    @Test
    public void testOAuthModuleStopped()
    {
        // the OAuth module stopped after the MQTT server started: the token
        // validator of the security manager has no OAuth module to ask
        ITokenValidator stopped = (token, onExpiry) -> {
            throw new IllegalStateException("No Token Validator implementation registered");
        };
        var config = new MqttServerConfig();
        config.requireAuth = true;
        config.tokenAuth = mixedConfig();
        var auth = new TestAuthenticator(config, stopped);
        assertNull(auth.user("alice", token("alice")));
        assertTrue(auth.tokenCheckProblemLogged.get());

        // passwords still work if allowed
        assertEquals("alice", auth.user("alice", PASSWORD));
    }


    @Test
    public void testPasswordLoginWhenAllowed()
    {
        var auth = authenticator(mixedConfig(), true);
        assertEquals("alice", auth.user("alice", token("alice")));
        assertEquals("alice", auth.user("alice", PASSWORD));
        assertNull(auth.user("alice", "wrong"));
        assertEquals(List.of("alice", "alice"), passwordChecks);
    }


    @Test
    public void testTokenLoginOff()
    {
        // without token settings, a token is checked as a password
        var auth = authenticator(new TokenAuthConfig(), true);
        assertNull(auth.user("alice", token("alice")));
        assertEquals(List.of("alice"), passwordChecks);
    }


    @Test
    public void testAnonymousWhenAuthNotRequired()
    {
        assertEquals(ISecurityManager.ANONYMOUS_USER, authenticator(mixedConfig(), false).user(null, ""));
        assertNull(authenticator(mixedConfig(), true).user(null, ""));
        assertEquals(ISecurityManager.ANONYMOUS_USER, authenticator(new TokenAuthConfig(), false).user(null, ""));
    }
}
