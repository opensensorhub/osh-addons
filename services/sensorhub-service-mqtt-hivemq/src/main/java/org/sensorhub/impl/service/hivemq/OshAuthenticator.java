/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.
 
Copyright (C) 2021 Sensia Software LLC. All Rights Reserved.
 
******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.service.hivemq;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.eclipse.jetty.util.security.Credential;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.ITokenValidator;
import org.sensorhub.api.security.IUserInfo;
import org.sensorhub.impl.security.oauth.OAuthClient;
import org.slf4j.Logger;
import com.hivemq.extension.sdk.api.auth.SimpleAuthenticator;
import com.hivemq.extension.sdk.api.auth.parameter.SimpleAuthInput;
import com.hivemq.extension.sdk.api.auth.parameter.SimpleAuthOutput;
import com.hivemq.extension.sdk.api.packets.connect.ConnackReasonCode;
import com.hivemq.extension.sdk.api.services.Services;


public class OshAuthenticator implements SimpleAuthenticator
{
    final static String MQTT_USER_PROP = "MQTT_USER";
    final static int AUTH_TIMEOUT_MS = 5000;
    final static String NO_OAUTH_JAR_MSG = "Token login is on, but the node does not have the OAuth module "
        + "(the jar sensorhub-security-oauth, version 1.1.0 or later). The server refuses all token logins. "
        + "Add this jar to the node and start the node again, or set Token Login > Enabled to off. Cause: {}";
    
    final ISecurityManager securityMgr;
    final MqttServerConfig config;
    final Supplier<ITokenValidator> oauthModule;
    final Logger log;
    
    // The method of the extension that closes a connection when its token
    // expired: (client ID, connection ID). The OAuth module calls it at the
    // expiry time of the token.
    volatile BiConsumer<String, String> disconnectExpiredClient = (clientId, connId) -> {};
    
    // The log tells one time only that the OAuth module cannot check tokens:
    // with passwords allowed, each password login also goes to the token check
    final AtomicBoolean tokenCheckProblemLogged = new AtomicBoolean();
    
    
    OshAuthenticator(OshExtension oshExt)
    {
        this(oshExt.service.getParentHub().getSecurityManager(), oshExt.service.getConfiguration(),
            () -> {
                // the token validator of the OAuth module, or null if the module is not started.
                // A LinkageError if the node does not have the jar of the OAuth module.
                // Not from the security manager: it gives a wrapper that is not a token validator
                var oauth = oshExt.service.getParentHub().getModuleRegistry().getModuleByType(OAuthClient.class);
                return oauth != null && oauth.getAuthenticator() instanceof ITokenValidator validator ? validator : null;
            }, oshExt.log);
    }


    /**
     * @param oauthModule gives the OAuth module of the node, or null if the
     * node has none. It is read at each token login, because the OAuth module
     * can start after the MQTT server. It gives a LinkageError if the node
     * does not have the jar of the OAuth module.
     */
    OshAuthenticator(ISecurityManager securityMgr, MqttServerConfig config, Supplier<ITokenValidator> oauthModule, Logger log)
    {
        this.securityMgr = securityMgr;
        this.config = config;
        this.oauthModule = oauthModule;
        this.log = log;

        var anon = config.requireAuth ? "" : ". Connections without a user name are accepted (requireAuth is off)";
        if (isTokenOnly())
            log.info("MQTT login: token only, passwords are refused. The OAuth module checks the tokens{}", anon);
        else if (isTokenLoginOn())
            log.warn("MQTT login: token and password (allowPasswordLogin is on). The OAuth module checks the tokens{}", anon);
        else
            log.info("MQTT login: password{}", anon);

        // tell the operator at start, not only at the first token login
        if (isTokenLoginOn())
        {
            try
            {
                // the Java VM loads the class here
                OAuthClient.class.getName();
            }
            catch (LinkageError e)
            {
                log.error(NO_OAUTH_JAR_MSG, e.toString());
            }
        }
    }


    @Override
    public void onConnect(SimpleAuthInput authInput, SimpleAuthOutput authOutput)
    {
        var async = authOutput.async(Duration.ofMillis(AUTH_TIMEOUT_MS));
        
        Services.extensionExecutorService().submit(() -> {
            try
            {
                var userID = authInput.getConnectPacket().getUserName().orElse(null);
                var pwd = authInput.getConnectPacket().getPassword()
                    .map(buf -> StandardCharsets.UTF_8.decode(buf).toString())
                    .orElse("");
                
                // The extension knows by this ID which connection has the client ID now.
                // If the login uses a token, the OAuth module runs the task when the token expires
                var clientId = authInput.getClientInformation().getClientId();
                var connId = UUID.randomUUID().toString();
                var user = authenticate(userID, pwd, () -> disconnectExpiredClient.accept(clientId, connId));
                if (user != null)
                {
                    var attrs = authInput.getConnectionInformation().getConnectionAttributeStore();
                    attrs.putAsString(MQTT_USER_PROP, user);
                    attrs.putAsString(OshExtension.CONN_PROP, connId);
                    authOutput.authenticateSuccessfully();
                }
                else
                    authOutput.failAuthentication(ConnackReasonCode.BAD_USER_NAME_OR_PASSWORD);
            }
            catch (Exception e)
            {
                log.error("Error checking MQTT credentials", e);
                authOutput.failAuthentication(ConnackReasonCode.BAD_USER_NAME_OR_PASSWORD);
            }
            finally
            {
                async.resume();
            }
        });
    }


    /**
     * Check the credentials of a CONNECT. The checks, in this order:
     * 1. Token login is on, and the OAuth module accepts the password as an
     *    access token: this is a token login. The MQTT user name must be
     *    equal to the user of the token. If not, the connection is refused.
     *    The OAuth module also has the timer of the token: it runs
     *    onTokenExpiry when the token expires.
     * 2. Token login is on, and the config does not allow passwords: the
     *    connection is refused.
     * 3. The password of the OSH user. This is the only check if token login
     *    is off.
     * 4. A CONNECT without a user name, or a node without access control:
     *    the connection gets the anonymous user if requireAuth is off.
     * The server does not look into the password to find out if it is a
     * token: only the OAuth module can tell.
     * @param onTokenExpiry the task that closes the connection
     * @return the OSH user of the connection, or null to refuse the
     * connection
     */
    String authenticate(String userID, String pwd, Runnable onTokenExpiry)
    {
        if (userID != null && isTokenLoginOn())
        {
            // 1. the OAuth module checks the token, as it does for HTTP. It gives the
            // OSH user of the token, and it adds and removes the users of tokens
            var tokenUser = pwd.isEmpty() ? null : checkToken(pwd, onTokenExpiry);
            if (tokenUser != null)
            {
                if (!userID.equals(tokenUser.getId()))
                {
                    log.debug("Token login refused for user {}: the MQTT username is not equal to the user ID of the token", userID);
                    return null;
                }

                return userID;
            }

            // 2. not a valid token of an OSH user. A CONNECT without a user name
            // is not a login: see requireAuth
            if (isTokenOnly())
            {
                log.debug("Login refused for user {}: only token login is allowed, and the OAuth module did not accept the password as a token of an OSH user (see the log of the OAuth module, or the error above)", userID);
                return null;
            }
        }

        // 3. check user exists and password matches
        if (userID != null && isAccessControlEnabled())
            return checkPassword(userID, pwd.toCharArray()) ? userID : null;

        // 4. no user to check: the anonymous user, if the config accepts it
        if (!config.requireAuth)
            return ISecurityManager.ANONYMOUS_USER;

        return null;
    }


    /**
     * @return true if the server accepts access tokens as the MQTT password
     */
    boolean isTokenLoginOn()
    {
        return config.tokenAuth != null && config.tokenAuth.enabled;
    }


    /**
     * @return true if a user can log in with a token only: token login is on
     * and the config does not allow password login. This is also true if the
     * OAuth module cannot check tokens (not on the node, not started or
     * settings not valid): the server then refuses all users, it does not go
     * back to passwords.
     */
    boolean isTokenOnly()
    {
        return isTokenLoginOn() && !config.tokenAuth.allowPasswordLogin;
    }


    boolean isAccessControlEnabled()
    {
        return securityMgr.isAccessControlEnabled();
    }


    /**
     * Ask the OAuth module of the node to check an access token
     * @param onExpiry the task that the OAuth module runs when the token
     * expires, if it accepts the token
     * @return the OSH user of the token, or null if the token is refused,
     * its user is not an OSH user, or the OAuth module cannot check it (it
     * is not on the node or it is not started)
     */
    IUserInfo checkToken(String token, Runnable onExpiry)
    {
        try
        {
            var validator = oauthModule.get();
            if (validator == null)
            {
                if (tokenCheckProblemLogged.compareAndSet(false, true))
                    log.warn("Token login refused: the node has no started OAuth module");
                return null;
            }
            return validator.validateToken(token, onExpiry);
        }
        catch (LinkageError e)
        {
            // the jar of the OAuth module is not on the node, or it is too old
            if (tokenCheckProblemLogged.compareAndSet(false, true))
                log.error(NO_OAUTH_JAR_MSG, e.toString());
            return null;
        }
    }


    boolean checkPassword(String userID, char[] pwd)
    {
        var user = securityMgr.getUserRegistry().get(userID);
        return user != null && passwordMatches(user.getPassword(), pwd);
    }


    /**
     * Check the password of a CONNECT against the stored password of the user
     * @return false if one of the two passwords is null or empty: a user
     * without a password cannot log in with a password
     */
    static boolean passwordMatches(String storedPwd, char[] pwd)
    {
        if (storedPwd == null || storedPwd.isEmpty() || pwd == null || pwd.length == 0)
            return false;
        
        return Credential.getCredential(storedPwd).check(pwd);
    }
}
