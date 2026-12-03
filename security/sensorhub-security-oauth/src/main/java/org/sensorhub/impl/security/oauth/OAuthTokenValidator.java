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

import org.sensorhub.api.security.IUserInfo;


/**
 * <p>
 * Gives the token check of the OAuth module to the modules that accept
 * tokens on other protocols than HTTP (for example the MQTT server). The
 * check is the method {@link OAuthAuthenticator#validateToken(String, Runnable)}
 * of the authenticator of the module. The module also tells the caller when
 * the token expires.
 * </p><p>
 * This class is needed until a module can get the authenticator from the
 * security manager as a token validator (the ITokenValidator interface that
 * is planned for sensorhub-core).
 * </p>
 */
public final class OAuthTokenValidator
{
    private OAuthTokenValidator()
    {
    }


    /**
     * Checks a token with the authenticator of an OAuth module
     * (see {@link OAuthAuthenticator#validateToken(String, Runnable)})
     * @param oauthModule the OAuth module of the node
     * @param token the access token, in its encoded form
     * @param onExpiry the task to run when the token expires, if the token is
     * accepted (for example to close the connection of the login), or null
     * @return the user of the login, or null if the token is refused, its
     * user is not a user of this node, or the module is not started
     */
    public static IUserInfo validateToken(OAuthClient oauthModule, String token, Runnable onExpiry)
    {
        var auth = oauthModule.authenticator;
        return auth instanceof OAuthAuthenticator ? ((OAuthAuthenticator)auth).validateToken(token, onExpiry) : null;
    }
}
