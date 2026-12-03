/***************************** BEGIN LICENSE BLOCK ***************************

 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2012-2025 Sensia Software LLC. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.security.oauth;

import com.auth0.jwk.JwkException;
import com.auth0.jwk.JwkProvider;
import com.auth0.jwk.JwkProviderBuilder;
import com.auth0.jwk.NetworkException;
import com.auth0.jwk.RateLimitReachedException;
import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.net.HttpHeaders;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.apache.oltu.oauth2.client.OAuthClient;
import org.apache.oltu.oauth2.client.URLConnectionClient;
import org.apache.oltu.oauth2.client.request.OAuthBearerClientRequest;
import org.apache.oltu.oauth2.client.request.OAuthClientRequest;
import org.apache.oltu.oauth2.client.response.OAuthAuthzResponse;
import org.apache.oltu.oauth2.client.response.OAuthJSONAccessTokenResponse;
import org.apache.oltu.oauth2.client.response.OAuthResourceResponse;
import org.apache.oltu.oauth2.common.OAuth;
import org.apache.oltu.oauth2.common.OAuth.HttpMethod;
import org.apache.oltu.oauth2.common.exception.OAuthProblemException;
import org.apache.oltu.oauth2.common.exception.OAuthSystemException;
import org.apache.oltu.oauth2.common.message.types.GrantType;
import org.eclipse.jetty.security.ServerAuthException;
import org.eclipse.jetty.security.UserAuthentication;
import org.eclipse.jetty.security.authentication.LoginAuthenticator;
import org.eclipse.jetty.security.authentication.SessionAuthentication;
import org.eclipse.jetty.server.Authentication;
import org.eclipse.jetty.server.Authentication.User;
import org.eclipse.jetty.server.UserIdentity;
import org.eclipse.jetty.servlets.CrossOriginFilter;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.IUserInfo;
import org.sensorhub.impl.service.OshLoginService;
import org.slf4j.Logger;
import org.vast.util.Asserts;

import javax.security.auth.Subject;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;


public class OAuthAuthenticator extends LoginAuthenticator {
    private static final String AUTH_METHOD_OAUTH2 = "OAUTH2";
    private static final String OAUTH_CODE_CALLBACK_PATH = "/oauthcode";
    private static final String LOGOUT_PATH = "/logout";

    // time limit to get the public keys of the issuer, so that a slow key
    // server does not block a login for long
    static final int JWKS_TIMEOUT_MS = 2000;

    private final Logger log;
    private final OAuthClientConfig config;
    private final String serverBaseUrl;
    private final boolean enableCORS;
    private final Map<String, OAuthState> generatedState;
    private final ISecurityManager securityManager;

    private JwkProvider jwkProvider = null;

    static class OAuthState {
        String redirectUrl;

        OAuthState(String redirectUrl) {
            this.redirectUrl = redirectUrl;
        }
    }


    public OAuthAuthenticator(OAuthClientConfig config, String serverBaseUrl, boolean enableCORS, ISecurityManager securityManager, Logger log) {
        this.log = Asserts.checkNotNull(log, Logger.class);

        this.config = Asserts.checkNotNull(config, OAuthClientConfig.class);
        Asserts.checkNotNullOrEmpty("The userIdField config property must be configured", config.userIdField);

        if (!serverBaseUrl.contains("localhost")) {
            this.serverBaseUrl = serverBaseUrl.endsWith("/") ?
                    serverBaseUrl.substring(0, serverBaseUrl.length() - 1) : serverBaseUrl;
        } else
            this.serverBaseUrl = null;

        this.enableCORS = enableCORS;
        this.securityManager = securityManager;

        this.generatedState = CacheBuilder.newBuilder()
                .concurrencyLevel(4)
                .expireAfterWrite(60, TimeUnit.SECONDS)
                .<String, OAuthState>build()
                .asMap();

        var jwksUri = config.bearerTokenConfig.jwksUri;
        if (jwksUri != null && !jwksUri.isBlank()) {
            try {

                this.jwkProvider =
                        new JwkProviderBuilder(new URL(jwksUri))
                                .cached(config.bearerTokenConfig.cacheSize,
                                        Duration.of(config.bearerTokenConfig.cacheDuration, ChronoUnit.MINUTES))
                                .timeouts(JWKS_TIMEOUT_MS, JWKS_TIMEOUT_MS)
                                .build();

            } catch (MalformedURLException e) {

                log.error("Malformed JWK URI: {}", jwksUri, e);
            }
        }
    }


    @Override
    public String getAuthMethod() {
        return AUTH_METHOD_OAUTH2;
    }


    @Override
    public void prepareRequest(ServletRequest req) {
        // nothing to prepare
    }


    @Override
    public boolean secureResponse(ServletRequest req, ServletResponse resp, boolean mandatory, User user) throws ServerAuthException {
        return false;
    }


    /*
     * Creates the identity of a user that the OAuth provider has authenticated.
     * The token is the proof of identity, so no password login is done.
     */
    protected UserIdentity loginOAuthUser(String userId, HttpServletRequest request, HttpServletResponse response) {
        var user = (userId != null) ? securityManager.getUserInfo(userId) : null;
        if (user == null)
            return null;

        // a local account with a password must log in with that password
        if (!(user instanceof OAuthUser)) {
            var password = user.getPassword();
            if (password != null && !password.isEmpty())
                return null;
        }

        Principal principal = new OshLoginService.UserPrincipal(user);
        Subject subject = new Subject();
        subject.getPrincipals().add(principal);
        subject.setReadOnly();

        String[] roles = user.getRoles().toArray(new String[0]);
        UserIdentity identity = _loginService.getIdentityService().newUserIdentity(subject, principal, roles);
        renewSession(request, response);
        return identity;
    }


    @Override
    public Authentication validateRequest(ServletRequest req, ServletResponse resp, boolean mandatory) throws ServerAuthException {
        try {
            HttpServletRequest request = (HttpServletRequest) req;
            HttpServletResponse response = (HttpServletResponse) resp;

            // catch logout case
            if (request.getServletPath() != null && LOGOUT_PATH.equals(request.getServletPath())) {
                try {
                    request.logout();
                    var session = request.getSession(false);
                    if (session != null)
                        session.invalidate();

                    log.debug("Log out from auth provider @ {}", config.logoutEndpoint);
                    var adminUrl = request.getRequestURL().toString().replace(request.getServletPath(), "/admin");
                    setCorsHeaders(request, response);
                    response.sendRedirect(config.logoutEndpoint + "?client_id=" + config.clientID + "&post_logout_redirect_uri=" + adminUrl);
                    return Authentication.SEND_CONTINUE;
                } catch (ServletException e) {
                    log.error("Error while logging out", e);
                    return Authentication.SEND_FAILURE;
                }
            }

            // check for cached session
            // do not create a session here: requests that carry their own credentials
            // (bearer token, basic auth) or no credentials must stay stateless
            HttpSession session = request.getSession(false);
            if (session != null) {
                var cachedSession = session.getAttribute(SessionAuthentication.__J_AUTHENTICATED);
                if (cachedSession instanceof User) {
                    if (!_loginService.validate(((User) cachedSession).getUserIdentity()))
                        session.removeAttribute(SessionAuthentication.__J_AUTHENTICATED);
                    else
                        return (User) cachedSession;
                }
            }


            String accessToken = null;
            String idToken = null;
            String postLoginRedirectUrl = null;
            String oauthCallbackUrl = getCallbackBaseUrl(request) + OAUTH_CODE_CALLBACK_PATH;
            String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
            JsonElement userInfo = null;

            OAuthClient oAuthClient = new OAuthClient(new URLConnectionClient());

            // if calling back from provider with auth code, get access token
            if (OAUTH_CODE_CALLBACK_PATH.equals(request.getServletPath()) &&
                    request.getParameter(OAuth.OAUTH_STATE) != null) {
                String code = null;
                OAuthState state = null;
                try {
                    // decode request received from auth provider
                    OAuthAuthzResponse oar = OAuthAuthzResponse.oauthCodeAuthzResponse(request);

                    // check state parameter
                    // only continue if state is valid
                    if ((state = generatedState.remove(oar.getState())) != null) {
                        code = oar.getCode();
                        postLoginRedirectUrl = state.redirectUrl;
                        log.debug("OAuth Code={}, Redirect={}", code, postLoginRedirectUrl);
                    } else {
                        log.error("Invalid or expired state in oauth callback: {}", oar.getState());
                        response.sendError(HttpServletResponse.SC_FORBIDDEN);
                        return Authentication.SEND_FAILURE;
                    }
                } catch (OAuthProblemException e) {
                    log.error("Bad auth code callback: {} - {}", e.getError(), e.getDescription());
                }

                try {
                    if (code != null) {
                        OAuthClientRequest authRequest = OAuthClientRequest
                                .tokenLocation(config.tokenEndpoint)
                                .setGrantType(GrantType.AUTHORIZATION_CODE)
                                .setCode(code)
                                .setClientId(config.clientID)
                                .setClientSecret(config.clientSecret)
                                .setRedirectURI(oauthCallbackUrl)
                                .buildBodyMessage();
                        authRequest.addHeader("Accept", "application/json");

                        OAuthJSONAccessTokenResponse oAuthResponse = oAuthClient.accessToken(authRequest, HttpMethod.POST);
                        log.debug("Token Endpoint Response: {}", oAuthResponse.getBody());

                        idToken = oAuthResponse.getParam("id_token");
                        accessToken = oAuthResponse.getAccessToken();
                    }
                } catch (OAuthProblemException e) {
                    log.error("Error received from token endpoint: {} - {}", e.getError(), e.getDescription());
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return Authentication.SEND_FAILURE;
                } catch (OAuthSystemException e) {
                    log.error("Error while requesting access token from {}", config.tokenEndpoint, e);
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, e.getMessage());
                    return Authentication.SEND_FAILURE;
                }
            }

            // if no OAuth token received check if credentials are provided in authorization header
            // and use back channel direct auth flow
            if (accessToken == null && authHeader != null && !request.getServletPath().equals("/admin")) {
                try {
                    var credentials = parseBasicAuth(authHeader);
                    if (credentials.length == 0) {
                        var clientCredentialsToken = parseBearerToken(authHeader);

                        // Validate client credentials token
                        if (clientCredentialsToken != null) {

                            log.debug("Client Credentials Token: {}", clientCredentialsToken);

                            // In validation we do not need to decode the entire token, just the header to perform validation
                            // the userInfo will be extracted further below as we assign this token if valid as the accessToken
                            // and idToken
                            try {

                                verifyBearerToken(clientCredentialsToken);

                                accessToken = idToken = clientCredentialsToken;

                                log.info("Using Client Credentials token as Id token");

                            } catch (JWTVerificationException e) {

                                log.error("Failed to verify client credentials token: {}", e.getMessage());
                                response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                                return Authentication.SEND_FAILURE;

                            } catch (JwkException e) {

                                // the token names a key that the issuer does not have
                                if (!isKeyServerError(e)) {
                                    log.error("Failed to verify client credentials token: {}", e.getMessage());
                                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                                    return Authentication.SEND_FAILURE;
                                }

                                log.error("Cannot complete authentication at endpoint: {}", rootMessage(e));
                                response.sendError(HttpServletResponse.SC_FORBIDDEN, e.getMessage());
                                return Authentication.SEND_FAILURE;
                            }

                        } else {

                            response.sendError(HttpServletResponse.SC_FORBIDDEN);
                            return Authentication.SEND_FAILURE;
                        }
                    } else {

                        // try to execute direct grant flow
                        OAuthClientRequest authRequest = OAuthClientRequest
                                .tokenLocation(config.tokenEndpoint)
                                .setGrantType(GrantType.PASSWORD)
                                .setClientId(config.clientID)
                                .setClientSecret(config.clientSecret)
                                .setUsername(credentials[0])
                                .setPassword(credentials[1])
                                .buildBodyMessage();
                        authRequest.addHeader("Accept", "application/json");

                        OAuthJSONAccessTokenResponse oAuthResponse = oAuthClient.accessToken(authRequest, HttpMethod.POST);
                        accessToken = oAuthResponse.getAccessToken();
                    }
                } catch (OAuthProblemException e) {
                    if (!mandatory)
                        return Authentication.UNAUTHENTICATED;

                    log.error("Error received from token endpoint: {} - {}", e.getError(), e.getDescription());
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return Authentication.SEND_FAILURE;
                } catch (OAuthSystemException e) {
                    log.error("Error while requesting access token from {}", config.tokenEndpoint, e);
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, e.getMessage());
                    return Authentication.SEND_FAILURE;
                }
            }

            // if token was obtained, get user info
            if ((accessToken != null)) {
                try {
                    String userId = null;

                    if (idToken != null) {
                        // if ID token, assume it's a JWT token that contains needed info
                        log.debug("ID Token = {}", idToken);

                        String[] chunks = idToken.split("\\.");
                        Base64.Decoder decoder = Base64.getUrlDecoder();
                        String header = new String(decoder.decode(chunks[0]));
                        String payload = new String(decoder.decode(chunks[1]));
                        log.debug("ID Token Header = {}", header);
                        log.debug("ID Token Payload = {}", payload);
                        userInfo = JsonParser.parseString(payload);
                    } else {
                        // if only an access token, we need to call the userinfo endpoint
                        log.debug("OAuth Token = {}", accessToken);

                        // request user info
                        OAuthClientRequest bearerClientRequest = new OAuthBearerClientRequest(config.userInfoEndpoint)
                                .setAccessToken(accessToken)
                                .buildHeaderMessage();
                        OAuthResourceResponse resourceResponse = oAuthClient.resource(bearerClientRequest, HttpMethod.GET, OAuthResourceResponse.class);
                        log.debug("UserInfo = {}", resourceResponse.getBody());
                        userInfo = JsonParser.parseString(resourceResponse.getBody());
                    }

                    // parse user ID and roles from json
                    userId = parseUserInfoJson(userInfo);
                    var roles = parseRolesFromJson(userInfo);

                    if (config.autoAddUser) {
                        // create user with roles returned by ISS (if any)
                        var oshUser = new OAuthUser(userId, roles);
                        securityManager.getUserRegistry().put(oshUser.getId(), oshUser);
                    }

                    // login and return UserAuth object
                    UserIdentity user = loginOAuthUser(userId, request, response);
                    if (user != null) {
                        UserAuthentication userAuth = new UserAuthentication(getAuthMethod(), user);
                        if (postLoginRedirectUrl != null) {
                            // browser login (authorization code callback): keep the login in a session
                            request.getSession(true).setAttribute(SessionAuthentication.__J_AUTHENTICATED, userAuth);
                            setCorsHeaders(request, response);
                            // no URL encoding here: the session is new in this request, so encoding
                            // would add the session ID to the URL. The session cookie carries it.
                            response.sendRedirect(postLoginRedirectUrl);
                            return Authentication.SEND_CONTINUE;
                        } else
                            return userAuth;
                    } else {
                        log.error("Unknown user: {}", userId);
                        response.sendError(HttpServletResponse.SC_FORBIDDEN);
                        return Authentication.SEND_FAILURE;
                    }
                } catch (OAuthProblemException e) {
                    log.error("Error received from authorization endpoint: {} - {}", e.getError(), e.getDescription());
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return Authentication.SEND_FAILURE;
                } catch (OAuthSystemException | IOException e) {
                    log.error("Cannot complete authentication at endpoint {}", config.tokenEndpoint, e);
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, e.getMessage());
                    return Authentication.SEND_FAILURE;
                }
            } else if (!mandatory) {
                // case of auth not needed
                return Authentication.NOT_CHECKED;
            }

            // else redirect to auth provider endpoint for first login
            try {
                // generate request to auth provider
                var state = UUID.randomUUID().toString();

                postLoginRedirectUrl = getCallbackBaseUrl(request)
                        + (request.getServletPath() != null ? request.getServletPath() : "")
                        + (request.getPathInfo() != null ? request.getPathInfo() : "")
                        + (request.getQueryString() != null ? "?" + request.getQueryString() : "");

                generatedState.put(state, new OAuthState(postLoginRedirectUrl));
                OAuthClientRequest authRequest = OAuthClientRequest.authorizationLocation(config.authzEndpoint)
                        .setClientId(config.clientID)
                        .setRedirectURI(oauthCallbackUrl)
                        .setResponseType(OAuth.OAUTH_CODE)
                        .setScope(config.authzScope)
                        .setState(state)
                        .buildQueryMessage();

                // send as redirect
                String loginUrl = authRequest.getLocationUri();
                log.debug("Redirecting to auth provider login @ {}", loginUrl);
                setCorsHeaders(request, response);
                response.sendRedirect(response.encodeRedirectURL(loginUrl));
                return Authentication.SEND_CONTINUE;
            } catch (OAuthSystemException e) {
                log.error("Cannot redirect to authentication endpoint {}", config.authzEndpoint, e);
                response.sendError(HttpServletResponse.SC_FORBIDDEN, e.getMessage());
                return Authentication.SEND_FAILURE;
            }
        } catch (IOException e) {
            log.error("Cannot send HTTP error", e);
            return Authentication.SEND_FAILURE;
        }
    }


    /*
     * Verifies a bearer token: signature with the public keys of the issuer
     * (JWKS), issuer, audience and expiry time
     * @return the verified token
     * @throws JWTVerificationException if the token is not valid
     * @throws JwkException if the public key cannot be found
     */
    DecodedJWT verifyBearerToken(String token) throws JwkException {

        var tokenConfig = config.bearerTokenConfig;
        if (jwkProvider == null)
            throw new JwkException("No JSON Web Key Set endpoint is configured");
        if (isBlank(tokenConfig.issuer))
            throw new JWTVerificationException("No token issuer is configured");
        if (isBlank(tokenConfig.audience))
            throw new JWTVerificationException("No token audience is configured");

        DecodedJWT jwt = JWT.decode(token);
        var jwk = jwkProvider.get(jwt.getKeyId());

        var verification = JWT.require(algorithm(jwt.getAlgorithm(), jwk.getPublicKey()))
                .withIssuer(tokenConfig.issuer)
                .withAudience(tokenConfig.audience)
                // a token must have an expiry time
                .withClaimPresence("exp");

        return verification.build().verify(jwt);
    }


    /*
     * Only signatures with a public key of the issuer are accepted. The key
     * type must match the algorithm of the token.
     */
    static Algorithm algorithm(String alg, PublicKey key) {
        try {
            switch (alg != null ? alg : "") {
                case "RS256": return Algorithm.RSA256((RSAPublicKey) key, null);
                case "RS384": return Algorithm.RSA384((RSAPublicKey) key, null);
                case "RS512": return Algorithm.RSA512((RSAPublicKey) key, null);
                case "ES256": return Algorithm.ECDSA256((ECPublicKey) key, null);
                case "ES384": return Algorithm.ECDSA384((ECPublicKey) key, null);
                case "ES512": return Algorithm.ECDSA512((ECPublicKey) key, null);
                default: throw new JWTVerificationException("Token algorithm not supported: " + alg);
            }
        } catch (ClassCastException e) {
            throw new JWTVerificationException("Token algorithm " + alg + " does not match the key type");
        }
    }


    /*
     * Returns true if the error comes from the key server (network error or
     * rate limit), not from the token. The key cache wraps network errors in
     * a SigningKeyNotFoundException, so the causes are checked too.
     */
    static boolean isKeyServerError(Throwable e) {
        for (var t = e; t != null; t = t.getCause()) {
            if (t instanceof NetworkException || t instanceof RateLimitReachedException)
                return true;
        }
        return false;
    }


    /*
     * Returns the message of the deepest cause that has one
     */
    static String rootMessage(Throwable e) {
        var msg = e.getMessage();
        for (var t = e.getCause(); t != null; t = t.getCause()) {
            if (t.getMessage() != null)
                msg = t.getMessage();
        }
        return msg;
    }


    static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }


    /**
     * Checks a bearer token as the HTTP login does, for the modules that
     * accept tokens on other protocols (for example MQTT). It does not add
     * the user to the user registry.
     * The method has the signature of the token validator interface that is
     * planned for sensorhub-core (ITokenValidator), so that this class can
     * implement the interface when it is available.
     * @param token the access token, in its encoded form
     * @return the user ID and the roles of the token, or null if the token
     * is refused or cannot be checked
     */
    public IUserInfo validateToken(String token) {
        try {
            DecodedJWT jwt = verifyBearerToken(token);

            String payload = new String(Base64.getUrlDecoder().decode(jwt.getPayload()), StandardCharsets.UTF_8);
            JsonElement userInfo = JsonParser.parseString(payload);
            String userId = parseUserInfoJson(userInfo);
            if (userId == null) {
                log.debug("Bearer token refused: no {} claim", config.userIdField);
                return null;
            }

            return new OAuthUser(userId, parseRolesFromJson(userInfo));
        } catch (JwkException e) {
            // the operator must know when the key server does not answer
            if (isKeyServerError(e) || jwkProvider == null)
                log.error("Cannot check bearer token: {}", rootMessage(e));
            else
                log.debug("Bearer token refused: {}", e.toString());
            return null;
        } catch (IOException | RuntimeException e) {
            log.debug("Bearer token refused: {}", e.toString());
            return null;
        }
    }


    private String getCallbackBaseUrl(HttpServletRequest request) {
        if (serverBaseUrl == null) {
            var requestUrl = request.getRequestURL();
            return requestUrl.substring(0, requestUrl.indexOf(request.getServletPath()));
        } else
            return serverBaseUrl + request.getContextPath();
    }



    private String[] parseBasicAuth(String credentials) {
        int space = credentials.indexOf(' ');
        if (space > 0) {
            String method = credentials.substring(0, space);
            if ("basic".equalsIgnoreCase(method)) {
                credentials = credentials.substring(space + 1);
                credentials = new String(Base64.getDecoder().decode(credentials), StandardCharsets.ISO_8859_1);
                int i = credentials.indexOf(':');
                if (i > 0) {
                    String username = credentials.substring(0, i);
                    String password = credentials.substring(i + 1);
                    return new String[]{username, password};
                }
            }
        }

        return new String[] {};
    }

    private String parseBearerToken(String credentials) {
        int space = credentials.indexOf(' ');
        if (space > 0) {
            String method = credentials.substring(0, space);
            if ("bearer".equalsIgnoreCase(method)) {
                return credentials.substring(space + 1);
            }
        }

        return null;
    }

    private String parseUserInfoJson(JsonElement json) throws IOException {
        var userIdField = goToJsonPath(json, config.userIdField);

        if (userIdField != null)
            return userIdField.getAsString();
        else
            return null;
    }


    private Collection<String> parseRolesFromJson(JsonElement json) throws IOException {
        var userRolesField = goToJsonPath(json, config.userRolesField);

        if (userRolesField != null && userRolesField.isJsonArray()) {
            var list = ImmutableList.<String>builder();
            list.add("anon");
            userRolesField.getAsJsonArray().forEach(item -> list.add(item.getAsString()));
            return list.build();
        } else
            return List.of("anon");
    }


    private JsonElement goToJsonPath(JsonElement json, String path) throws IOException {
        var pathElts = path.split("/");

        var elt = json;
        for (var name : pathElts) {
            if (elt.isJsonObject()) {
                elt = elt.getAsJsonObject().get(name);
                if (elt == null)
                    break;
            } else
                return null;
        }

        return elt;
    }


    private void setCorsHeaders(HttpServletRequest req, HttpServletResponse resp) throws ServerAuthException {
        if (enableCORS) {
            var origin = req.getHeader("Origin");
            if (origin != null) {
                resp.setHeader(CrossOriginFilter.ACCESS_CONTROL_ALLOW_ORIGIN_HEADER, origin);
                resp.setHeader(CrossOriginFilter.ACCESS_CONTROL_ALLOW_CREDENTIALS_HEADER, "true");
            }
        }
    }
}