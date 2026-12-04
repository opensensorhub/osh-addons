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
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.BeforeClass;
import org.junit.Test;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.impl.security.oauth.OAuthUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;


public class TestOshAuthenticator
{
    static final String ISSUER = "https://keycloak.example/realms/osh";
    static final String AUDIENCE = "osh";
    static final String KID = "key1";
    static final String PASSWORD = "secret";

    static KeyPair realmKeys;

    static final Logger LOG = LoggerFactory.getLogger(TestOshAuthenticator.class);

    final List<String> passwordChecks = new ArrayList<>();
    final List<String> tokenChecks = new ArrayList<>();

    // the expiry tasks that the server gave to the OAuth module with the tokens
    // that it accepted, and the users whose task ran
    final List<Runnable> oauthTasks = new ArrayList<>();
    final List<String> closedConnections = new ArrayList<>();

    // false: the user of a valid token is not an OSH user (autoAddUser of the OAuth module is off)
    boolean tokenUserKnown = true;


    @BeforeClass
    public static void createKeys() throws Exception
    {
        var gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        realmKeys = gen.generateKeyPair();
    }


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
       The token check of the OAuth module is replaced by a check with the test keys. The
       OAuth module also adds and removes the users of the tokens: see its tests. */
    class TestAuthenticator extends OshAuthenticator
    {
        boolean accessControl = true;
        final boolean oauthModule;

        TestAuthenticator(MqttServerConfig config, boolean oauthModule)
        {
            super(null, config, () -> null, LOG);
            this.oauthModule = oauthModule;
        }

        /* the OAuth module keeps the expiry task of a token that it accepts:
           the test runs the tasks when it wants */
        @Override
        OAuthUser checkToken(String token, Runnable onExpiry)
        {
            tokenChecks.add(token);
            var user = oauthModule && tokenUserKnown ? checkTestToken(token) : null;
            if (user != null)
                oauthTasks.add(onExpiry);
            return user;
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


    /* what the OAuth module does: check the signature, the issuer, the audience and the
       expiry if the token has one, then read the user ID and the Keycloak realm roles */
    static OAuthUser checkTestToken(String token)
    {
        try
        {
            var verified = JWT.require(Algorithm.RSA256((RSAPublicKey)realmKeys.getPublic(), null))
                .withIssuer(ISSUER)
                .withAudience(AUDIENCE)
                .build().verify(token);

            var roles = new ArrayList<String>(List.of("anon"));
            var realmAccess = verified.getClaim("realm_access").as(Object.class);
            if (realmAccess instanceof Map && ((Map<?,?>)realmAccess).get("roles") instanceof List)
            {
                for (var role: (List<?>)((Map<?,?>)realmAccess).get("roles"))
                    roles.add((String)role);
            }
            return new OAuthUser(verified.getClaim("preferred_username").asString(), roles);
        }
        catch (JWTVerificationException e)
        {
            return null;
        }
    }


    TestAuthenticator authenticator()
    {
        return authenticator(tokenConfig(), true);
    }


    static String token(String username, String issuer, String audience, Instant expiry, KeyPair keys)
    {
        var builder = JWT.create()
            .withKeyId(KID)
            .withIssuer(issuer)
            .withClaim("preferred_username", username);
        if (audience != null)
            builder.withAudience(audience);
        if (expiry != null)
            builder.withExpiresAt(expiry);
        return builder.sign(Algorithm.RSA256((RSAPublicKey)keys.getPublic(), (RSAPrivateKey)keys.getPrivate()));
    }


    static String token(String username)
    {
        return token(username, ISSUER, AUDIENCE, Instant.now().plusSeconds(300), realmKeys);
    }


    /* a token with the given value at the given path, as Keycloak does for realm_access/roles */
    static String tokenWithClaim(String username, String claim, Object value)
    {
        return JWT.create()
            .withKeyId(KID)
            .withIssuer(ISSUER)
            .withAudience(AUDIENCE)
            .withExpiresAt(Instant.now().plusSeconds(300))
            .withClaim("preferred_username", username)
            .withPayload(Map.of(claim, value))
            .sign(Algorithm.RSA256((RSAPublicKey)realmKeys.getPublic(), (RSAPrivateKey)realmKeys.getPrivate()));
    }


    static String tokenWithRoles(String username, String... roles)
    {
        return tokenWithClaim(username, "realm_access", Map.of("roles", List.of(roles)));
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
        var expired = token("alice", ISSUER, AUDIENCE, Instant.now().minusSeconds(60), realmKeys);
        assertNull(auth.user("alice", expired));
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
        // token login is on but the OAuth module cannot check tokens (it is not on the node,
        // it is not started or its settings are not valid): the server refuses all users,
        // it does not go back to passwords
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

        // the node does not have the jar of the OAuth module
        var noJar = new OshAuthenticator(null, config, () -> {
            throw new NoClassDefFoundError("org/sensorhub/impl/security/oauth/OAuthClient");
        }, LOG);
        assertNull(noJar.checkToken(token("alice"), () -> {}));

        // each password login also goes to the token check: the log has the cause one time only
        assertTrue(noModule.tokenCheckProblemLogged.get());
        assertTrue(noJar.tokenCheckProblemLogged.get());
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


    @Test
    public void testRefusedTokens()
    {
        // the OAuth module refuses the token
        assertNull(authenticator().user("alice", token("alice", ISSUER, AUDIENCE, Instant.now().minusSeconds(60), realmKeys)));
        assertNull(authenticator().user("alice", token("alice", "https://keycloak.example/realms/other", AUDIENCE, Instant.now().plusSeconds(300), realmKeys)));
        assertTrue(passwordChecks.isEmpty());
    }
}
