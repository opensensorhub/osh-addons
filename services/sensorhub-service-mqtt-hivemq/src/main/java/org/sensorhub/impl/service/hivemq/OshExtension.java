/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.
 
Copyright (C) 2012-2021 Sensia Software LLC. All Rights Reserved.
 
******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.service.hivemq;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.sensorhub.api.ISensorHub;
import org.sensorhub.api.comm.mqtt.IMqttServer;
import org.sensorhub.api.comm.mqtt.InvalidTopicException;
import org.sensorhub.api.comm.mqtt.MqttException;
import org.sensorhub.api.module.ModuleEvent.ModuleState;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.service.IHttpServer;
import org.sensorhub.utils.MapWithWildcards;
import org.slf4j.Logger;
import com.google.common.base.Strings;
import com.hivemq.embedded.EmbeddedExtension;
import com.hivemq.extension.sdk.api.ExtensionMain;
import com.hivemq.extension.sdk.api.annotations.NotNull;
import com.hivemq.extension.sdk.api.annotations.Nullable;
import com.hivemq.extension.sdk.api.client.ClientContext;
import com.hivemq.extension.sdk.api.client.parameter.InitializerInput;
import com.hivemq.extension.sdk.api.client.parameter.ListenerType;
import com.hivemq.extension.sdk.api.events.client.ClientLifecycleEventListener;
import com.hivemq.extension.sdk.api.events.client.ClientLifecycleEventListenerProvider;
import com.hivemq.extension.sdk.api.events.client.parameters.AuthenticationSuccessfulInput;
import com.hivemq.extension.sdk.api.events.client.parameters.ClientLifecycleEventListenerProviderInput;
import com.hivemq.extension.sdk.api.events.client.parameters.ConnectionStartInput;
import com.hivemq.extension.sdk.api.events.client.parameters.DisconnectEventInput;
import com.hivemq.extension.sdk.api.packets.general.Qos;
import com.hivemq.extension.sdk.api.parameter.ExtensionStartInput;
import com.hivemq.extension.sdk.api.parameter.ExtensionStartOutput;
import com.hivemq.extension.sdk.api.parameter.ExtensionStopInput;
import com.hivemq.extension.sdk.api.parameter.ExtensionStopOutput;
import com.hivemq.extension.sdk.api.packets.connect.ConnackReasonCode;
import com.hivemq.extension.sdk.api.packets.disconnect.DisconnectReasonCode;
import com.hivemq.extension.sdk.api.services.Services;
import com.hivemq.extension.sdk.api.services.builder.Builders;
import com.hivemq.extension.sdk.api.services.intializer.ClientInitializer;
import com.hivemq.extension.sdk.api.services.publish.Publish;


/**
 * <p>
 * HiveMQ extension that connects the embedded broker to the OSH modules that
 * own the topics (the handlers, see {@link IMqttServer.IMqttHandler}). It
 * checks the login of each client. It gives each SUBSCRIBE, UNSUBSCRIBE and
 * PUBLISH to the handler of the topic, and starts and stops the handler
 * subscriptions.
 * </p>
 *
 * <p><b>Three levels of state</b></p>
 * <ol>
 * <li>Connection: one network connection of a client. HiveMQ owns it. A
 * connection that logs in gets a connection ID ({@code CONN_PROP}).
 * {@code clientConns} holds, for each client ID, the connection that owns
 * the handler subscriptions of this client ID.</li>
 * <li>HiveMQ subscription: a topic filter in the session of a client ID.
 * HiveMQ owns it. In a persistent session, it stays after the connection
 * closes.</li>
 * <li>Handler subscription and OSH event bus subscription: a handler
 * subscription is an accepted {@code onSubscribe()} of the handler of a
 * topic, for one client ID. {@code clientTopics} holds the topics of each
 * client ID, and {@code clientUsers} holds its user. The handler gets the
 * user, not the client ID. It decides which OSH event bus subscriptions it
 * opens, and this class does not see them. For example, the CS API handler
 * opens one event bus subscription for all the clients of a data topic and
 * counts the clients. For an event topic or a wildcard filter, it only
 * checks the user. The handler sends each message with {@code publish()}.</li>
 * </ol>
 * <p>
 * Aim: while a client is connected, each topic in {@code clientTopics} has
 * one handler subscription, or waits for its handler. A client that is not
 * connected has no handler subscription. The comment of each method tells
 * which level it changes.
 * </p>
 *
 * <p><b>Events of a client, in order</b></p>
 * <ol>
 * <li>CONNECT: {@link OshAuthenticator} checks the credentials. If it
 * accepts them, it puts the OSH user and a new connection ID in the
 * connection attributes ({@code MQTT_USER_PROP}, {@code CONN_PROP}).</li>
 * <li>Login accepted: {@code connectionStarted()} makes this connection the
 * owner of the client ID.</li>
 * <li>CONNACK: {@code sessionStarted()} stops the handler subscriptions that
 * an earlier connection with the same client ID left. If HiveMQ has a
 * session for the client ID, {@code restoreSession()} starts a handler
 * subscription for each topic filter of the session. It checks each topic
 * as a new SUBSCRIBE of the user of this connection.</li>
 * <li>SUBSCRIBE: {@link OshSubscribeHandler} calls
 * {@code subscribeToTopic()}.</li>
 * <li>Message to the client: the handler calls {@code publish()}.
 * {@link OshDeliveryFilter} checks a message that matches only a wildcard
 * filter of the client.</li>
 * <li>PUBLISH from the client: {@link OshPublishHandler} gives the message
 * to the handler of the topic. HiveMQ does not send it to the
 * subscribers.</li>
 * <li>UNSUBSCRIBE: {@link OshUnsubscribeHandler} calls
 * {@code unsubscribeFromTopic()}.</li>
 * <li>Disconnect: {@code connectionClosed()} stops the handler subscriptions
 * of the client ID, if this connection is the owner.</li>
 * </ol>
 *
 * <p><b>Special cases</b></p>
 * <ul>
 * <li>A login fails with the client ID of a connected client: the
 * connection has no connection ID, so its disconnect stops nothing.</li>
 * <li>A second connection logs in with the same client ID (takeover): the
 * new connection becomes the owner, so the disconnect of the earlier
 * connection stops nothing.</li>
 * <li>A session topic is refused at restore (the resource is gone, or the
 * user does not have the permission): it is removed from the session in
 * HiveMQ.</li>
 * <li>A handler is registered after clients subscribed (for example, its
 * module starts again): {@code restoreSubscriptions()} starts its handler
 * subscriptions from {@code clientTopics}.</li>
 * </ul>
 * <p>
 * Token logins: when the token of a connection expires, the OAuth module
 * calls {@code disconnectExpiredClient()}.
 * </p>
 */
public class OshExtension implements ExtensionMain, EmbeddedExtension, IMqttServer
{
    static final String LOG_SUBSCRIBE_MSG = "Received SUBSCRIBE clientId={}, topic={}: ";
    static final String LOG_UNSUBSCRIBE_MSG = "Received UNSUBSCRIBE clientId={}, topic={}: ";
    static final String CONN_PROP = "OSH_CONN";
    
    MqttServer service;
    // topic prefix + "*" -> handler that owns these topics
    MapWithWildcards<IMqttHandler> handlers = new MapWithWildcards<>();
    // client ID -> topics that have a handler subscription, or that wait for their handler
    Map<String, Set<String>> clientTopics = new ConcurrentHashMap<>();
    // client ID -> OSH user of the client, to subscribe again when a handler is registered
    Map<String, String> clientUsers = new ConcurrentHashMap<>();
    // client ID -> ID of the connection that owns the handler subscriptions of the client.
    // Only this connection can stop them when it closes.
    Map<String, String> clientConns = new ConcurrentHashMap<>();
    // locks for the changes of owner and the work that depends on the owner
    final Object[] clientLocks = new Object[64];
    volatile WebSocketProxyServlet webSocketProxy;
    Logger log;
    
    
    public OshExtension(ISensorHub parentHub, MqttServer service)
    {
        this.service = service;
        this.log = service.getLogger();
        for (int i = 0; i < clientLocks.length; i++)
            clientLocks[i] = new Object();
    }
    
    
    // true when the login check and the topic checks are in place. HiveMQ
    // accepts all clients if the extension did not start. The server sets it
    // to false when it stops.
    volatile boolean started;


    /**
     * Gives HiveMQ the callbacks of this extension. Each callback handles
     * events of a client:
     * <ul>
     * <li>authenticator: CONNECT</li>
     * <li>subscription authorizer: SUBSCRIBE</li>
     * <li>interceptors of each connection (client initializer): UNSUBSCRIBE,
     * PUBLISH from the client, PUBLISH to the client</li>
     * <li>lifecycle listener: login accepted, connection closed</li>
     * <li>CONNACK interceptor: start of the session of a connection</li>
     * </ul>
     */
    @Override
    public void extensionStart(ExtensionStartInput extensionStartInput, ExtensionStartOutput extensionStartOutput)
    {
        // set authenticator to validate credentials on CONNECT
        // token logins are disconnected when the token expires
        var oshAuth = new OshAuthenticator(this);
        oshAuth.disconnectExpiredClient = this::disconnectExpiredClient;
        Services.securityRegistry().setAuthenticatorProvider(authProviderInput -> {
            return oshAuth;
        });
            
        // set authorizers to authorize and handle incoming SUBSCRIBE and PUBLISH
        // SUBSCRIBE: the authorizer calls subscribeToTopic().
        // PUBLISH: the authorizer does nothing. The publish handler below handles it
        var oshAuthz = new OshAuthorizers(this);
        Services.securityRegistry().setAuthorizerProvider(authorizerProviderInput -> {
            return oshAuthz;
        });
        
        // set client initializer to handle UNSUBSCRIBE and prevent direct PUBLISH
        var unsubHandler = new OshUnsubscribeHandler(this);
        var publishHandler = new OshPublishHandler(this);
        var deliveryFilter = new OshDeliveryFilter(this);
        Services.initializerRegistry().setClientInitializer(new ClientInitializer() {
            @Override
            public void initialize(InitializerInput initializerInput, ClientContext clientContext)
            {
                // add interceptors to the context of the connecting client
                clientContext.addUnsubscribeInboundInterceptor(unsubHandler);
                clientContext.addPublishInboundInterceptor(publishHandler);
                clientContext.addPublishOutboundInterceptor(deliveryFilter);
            }
        });

        // set client listener to clean subscriptions on DISCONNECT
        // according to HiveMQ docs, this should handle both clean and dirty disconnect cases
        Services.eventRegistry().setClientLifecycleEventListener(new ClientLifecycleEventListenerProvider() {
            @Override
            public ClientLifecycleEventListener getClientLifecycleEventListener(ClientLifecycleEventListenerProviderInput clientLifecycleEventListenerProviderInput)
            {
                return new ClientLifecycleEventListener() {
                    @Override
                    public void onMqttConnectionStart(ConnectionStartInput connectionStartInput)
                    {
                        var clientId = connectionStartInput.getClientInformation().getClientId();
                        log.debug("Client {} connected", clientId);
                    }

                    @Override
                    public void onAuthenticationSuccessful(AuthenticationSuccessfulInput authenticationSuccessfulInput)
                    {
                        var connId = authenticationSuccessfulInput.getConnectionInformation()
                            .getConnectionAttributeStore().getAsString(CONN_PROP).orElseThrow();
                        connectionStarted(authenticationSuccessfulInput.getClientInformation().getClientId(), connId);
                    }

                    @Override
                    public void onDisconnect(DisconnectEventInput disconnectEventInput)
                    {
                        var clientId = disconnectEventInput.getClientInformation().getClientId();
                        log.debug("Client {} disconnected", clientId);
                        
                        connectionClosed(clientId, disconnectEventInput.getConnectionInformation()
                            .getConnectionAttributeStore().getAsString(CONN_PROP).orElse(null));
                    }
                };
            }
        });

        // start the handler subscriptions of a persistent session again when its client
        // connects again. HiveMQ kept the HiveMQ subscriptions, but the handler
        // subscriptions stopped when the earlier connection closed
        Services.interceptorRegistry().setConnackOutboundInterceptorProvider(providerInput -> (connackIn, connackOut) -> {
            var connack = connackIn.getConnackPacket();
            if (connack.getReasonCode() != ConnackReasonCode.SUCCESS)
                return;

            var clientId = connackIn.getClientInformation().getClientId();
            var attrs = connackIn.getConnectionInformation().getConnectionAttributeStore();
            var userId = attrs.getAsString(OshAuthenticator.MQTT_USER_PROP).orElse(ISecurityManager.ANONYMOUS_USER);
            var connId = attrs.getAsString(CONN_PROP).orElse(null);

            sessionStarted(clientId);

            if (connack.getSessionPresent() && connId != null)
            {
                Services.subscriptionStore().getSubscriptions(clientId).whenCompleteAsync((subs, e) -> {
                    if (e != null)
                    {
                        log.error("Cannot read the session subscriptions of client {}", clientId, e);
                        return;
                    }

                    var topics = new ArrayList<String>();
                    for (var sub: subs)
                        topics.add(sub.getTopicFilter());
                    restoreSession(userId, clientId, connId, topics);
                }, Services.extensionExecutorService());
            }
        });
        
        // deploy websocket proxy if configured
        var config = service.getConfiguration();
        if (config.enableWebSocketProxy && !Strings.isNullOrEmpty(config.webSocketProxyEndpoint))
        {
            for (var l: extensionStartInput.getServerInformation().getListener())
            {
                if (l.getListenerType() == ListenerType.TCP_LISTENER)
                {
                    deployWebSocketProxy(config.webSocketProxyEndpoint, l.getPort());
                    break;
                }
            }
        }

        started = true;
    }
    
    
    /**
     * A client logged in: its connection now owns the handler subscriptions
     * of the client ID. Only the owner changes here. After a takeover, the
     * handler subscriptions of the earlier connection stay until
     * {@code sessionStarted()} of the new connection.
     * @param connId the ID that the authenticator gave to the connection
     */
    void connectionStarted(String clientId, String connId)
    {
        synchronized (clientLock(clientId))
        {
            clientConns.put(clientId, connId);
        }
    }


    /**
     * The server accepted a connection: stop the handler subscriptions that
     * an earlier connection with the same client ID left (takeover). The
     * client has not sent a SUBSCRIBE on the new connection yet. This method
     * does not change the HiveMQ subscriptions.
     */
    void sessionStarted(String clientId)
    {
        synchronized (clientLock(clientId))
        {
            releaseClient(clientId);
        }
    }


    /**
     * @return the lock of a client ID (64 locks for all the client IDs).
     * {@code connectionStarted()}, {@code sessionStarted()},
     * {@code connectionClosed()} and {@code restoreSession()} take it, so
     * that the owner does not change while they work. A SUBSCRIBE, an
     * UNSUBSCRIBE and {@code restoreSubscriptions()} do not take it.
     */
    Object clientLock(String clientId)
    {
        return clientLocks[Math.floorMod(clientId.hashCode(), clientLocks.length)];
    }


    /**
     * A connection closed: stop the handler subscriptions of its client ID.
     * Nothing is done if the connection does not own them. This is a
     * connection that did not log in (for example a wrong password with the
     * client ID of a connected client), or a connection that a new connection
     * with the same client ID replaced. This method does not change the
     * HiveMQ subscriptions.
     * @param connId ID of the connection, or null if it did not log in
     */
    void connectionClosed(String clientId, String connId)
    {
        if (connId == null)
            return;

        synchronized (clientLock(clientId))
        {
            if (clientConns.remove(clientId, connId))
                releaseClient(clientId);
        }
    }


    /**
     * Stop the handler subscriptions of a client and forget its topics and
     * its user. This method does not change the HiveMQ subscriptions. The
     * callers hold the lock of the client ID.
     */
    void releaseClient(String clientId)
    {
        clientUsers.remove(clientId);
        var topicList = clientTopics.remove(clientId);
        if (topicList != null)
        {
            for (var topic: topicList)
            {
                // no handler: the topic waited for its handler, or its handler was
                // unregistered
                var handler = handlers.get(topic);
                if (handler != null)
                {
                    log.debug("Unsubscribing {} from {}", clientId, topic);
                    try {
                        handler.onUnsubscribe("anon", topic, OshExtension.this);
                    }
                    catch (MqttException e)
                    {
                        // ignored: the other topics are still stopped
                    }
                }
            }
        }
    }


    /**
     * Start the handler subscriptions of a persistent session again. HiveMQ
     * keeps the HiveMQ subscriptions while the client is not connected, but
     * the handler subscriptions stop when the connection closes.
     * Each topic is checked as a new SUBSCRIBE of the user of the new
     * connection. A topic that is refused now is removed from the session in
     * HiveMQ.
     * Nothing is done if the connection does not own the client ID now: it
     * closed, or a new connection replaced it and does its own restore.
     * @param connId ID of the connection that asks for the restore
     * @param topics topic filters of the session in HiveMQ
     */
    void restoreSession(String userId, String clientId, String connId, Collection<String> topics)
    {
        synchronized (clientLock(clientId))
        {
            if (!connId.equals(clientConns.get(clientId)))
            {
                log.debug("Session of client {} not restored: its connection closed", clientId);
                return;
            }

            doRestoreSession(userId, clientId, topics);
        }
    }


    /**
     * The work of {@code restoreSession()}, for each topic filter that
     * HiveMQ kept in the session. Three cases:
     * the handler accepts the topic (the handler subscription starts),
     * no handler is registered for the topic (the topic waits),
     * or there is an error (the HiveMQ subscription is removed).
     */
    private void doRestoreSession(String userId, String clientId, Collection<String> topics)
    {
        int restored = 0, removed = 0;

        for (var topic: topics)
        {
            try
            {
                if (subscribeToTopic(userId, clientId, topic))
                {
                    restored++;
                    log.debug("Restored session subscription of {} to {}", clientId, topic);
                }
                else
                {
                    // no handler now: keep the topic, registerHandler() starts it
                    // when the handler comes back (see restoreSubscriptions)
                    clientTopics.computeIfAbsent(clientId, k -> ConcurrentHashMap.newKeySet()).add(topic);
                    clientUsers.put(clientId, userId);
                    log.debug("Session subscription of {} to {} waits for its handler", clientId, topic);
                }
            }
            catch (Exception e)
            {
                // for example, the resource is gone or the user does not have the
                // permission. A HiveMQ subscription must not stay without a handler subscription
                log.debug("Cannot restore session subscription of {} to {}: {}", clientId, topic, e.getMessage());
                removeBrokerSubscription(clientId, topic);
                removed++;
            }
        }

        if (restored + removed > 0)
            log.info("Restored {} session subscription(s) of client {}, removed {}", restored, clientId, removed);
    }


    /**
     * The token of a connection expired: close the connection. The OAuth
     * module calls this method at the expiry time of the token.
     * Nothing is done if the connection is not the connection of the client
     * ID now: it closed, or the client connected again with the same client
     * ID (for example with a new token). The server closes by client ID, so
     * it must not close this later connection. {@code connectionClosed()}
     * then stops the handler subscriptions.
     * @param connId ID of the connection that logged in with the token
     */
    void disconnectExpiredClient(String clientId, String connId)
    {
        if (!started || !connId.equals(clientConns.get(clientId)))
            return;

        log.debug("Token of client {} expired: disconnecting", clientId);
        disconnectBrokerClient(clientId);
    }


    /** Close the connection of a client in HiveMQ, with the reason that its token expired */
    void disconnectBrokerClient(String clientId)
    {
        Services.clientService()
            .disconnectClient(clientId, false, DisconnectReasonCode.NOT_AUTHORIZED, "The access token expired")
            .whenComplete((found, e) -> {
                if (e != null)
                    log.error("Cannot disconnect client {} with an expired token", clientId, e);
                else if (!Boolean.TRUE.equals(found))
                    log.debug("Client {} with an expired token is not connected", clientId);
            });
    }
    
    
    /**
     * Deploy the websocket endpoint on the HTTP server of the node. The proxy
     * opens one TCP connection to the MQTT port for each websocket, so a
     * websocket client is a usual connection for HiveMQ and for this class.
     */
    void deployWebSocketProxy(String endPoint, int mqttPort)
    {
        service.getParentHub().getModuleRegistry().waitForModuleType(IHttpServer.class, ModuleState.STARTED)
            .thenAccept(http -> {
                if (http != null)
                {
                    try
                    {
                        var mqttAddress = new InetSocketAddress(InetAddress.getLocalHost(), mqttPort);
                        webSocketProxy = new WebSocketProxyServlet(mqttAddress, log);
                        http.deployServlet(webSocketProxy, endPoint);
                    }
                    catch (Exception e)
                    {
                        service.reportError("Error creating websocket proxy", e);
                    }
                }
            })
            .orTimeout(10, TimeUnit.SECONDS)
            .exceptionally(e -> {
                service.reportError("No HTTP server available to deploy websocket proxy", e);
                return null;
            });
    }
    
    
    /**
     * Start the handler subscription of a client to a topic. The callers are
     * {@link OshSubscribeHandler} (a SUBSCRIBE of a connected client) and
     * {@code doRestoreSession()} (a topic filter that HiveMQ kept in a
     * session). This method does not change the HiveMQ subscription.
     * <ul>
     * <li>No handler is registered for the topic: returns false. A SUBSCRIBE
     * is then refused (Topic filter invalid). A session topic then waits for
     * its handler.</li>
     * <li>The topic is a wildcard filter and the handler does not accept
     * wildcard filters: throws {@code InvalidTopicException}.</li>
     * <li>The client already has this topic (a second SUBSCRIBE to the same
     * topic): the handler is not called again. Returns true.</li>
     * <li>A new topic for the client: {@code onSubscribe()} of the handler
     * checks the user and the topic. If it throws, the topic is not recorded.
     * If not, the topic is recorded. Returns true.</li>
     * </ul>
     * @throws MqttException if the handler refuses the topic. A handler can
     * also refuse with an unchecked exception, for example
     * {@code AccessControlException}
     */
    boolean subscribeToTopic(String userId, String clientId, String topic) throws MqttException
    {
        // if a handler is found, use it to authorize/subscribe to this topic
        var handler = handlers.get(topic);
        if (handler != null)
        {
            // only handlers that check each message can take wildcard filters
            if (isFilter(topic) && !handler.supportsWildcards())
                throw new InvalidTopicException("Wildcard topic filters are not supported on this topic");

            // the handler is called one time for each client and topic, because
            // a handler can count its clients
            var topics = clientTopics.computeIfAbsent(clientId, k -> ConcurrentHashMap.newKeySet());
            if (!topics.contains(topic))
            {
                log.debug(LOG_SUBSCRIBE_MSG + "Handled by {}",
                    clientId, topic, handler.getClass().getSimpleName());

                // record the topic only after the handler accepts it,
                // so a retry of a rejected subscribe is checked again
                handler.onSubscribe(userId, topic, this);

                // a parallel subscribe to the same topic was recorded first:
                // tell the handler to stop this second one
                if (!topics.add(topic))
                    handler.onUnsubscribe(userId, topic, this);

                // keep the user to subscribe again if the handler restarts
                clientUsers.put(clientId, userId);
            }
            
            return true;
        }
        
        return false;
    }
    
    
    /**
     * Stop the handler subscription of a client to a topic. The caller is
     * {@link OshUnsubscribeHandler}, for each topic filter of an UNSUBSCRIBE.
     * This method does not change the HiveMQ subscription.
     * <ul>
     * <li>The client has the topic and its handler is registered: the topic
     * is removed from the topics of the client, and
     * {@code onUnsubscribe()} of the handler is called. Returns true.</li>
     * <li>The client does not have the topic (it did not subscribe, the
     * SUBSCRIBE was refused, or this is a second UNSUBSCRIBE): the handler is
     * not called. Returns false.</li>
     * <li>No handler is registered for the topic now: nothing is done, and a
     * topic that the client has stays in {@code clientTopics}. Returns
     * false.</li>
     * </ul>
     */
    boolean unsubscribeFromTopic(String userId, String clientId, String topic) throws MqttException
    {
        var handler = handlers.get(topic);
        if (handler != null)
        {
            var topicList = clientTopics.get(clientId);
            if (topicList != null && topicList.remove(topic))
            {
                log.debug(LOG_UNSUBSCRIBE_MSG + "Handled by {}",
                    clientId, topic, handler.getClass().getSimpleName());
                
                // unsubscribe using OSH handler
                handler.onUnsubscribe(userId, topic, this);
                
                return true;
            }
        }
        
        return false;
    }


    static boolean isFilter(String topic)
    {
        return topic.indexOf('+') >= 0 || topic.indexOf('#') >= 0;
    }
    
    
    /**
     * @return true if the client subscribed to this exact topic. Its handler
     * checked the subscription, so its messages can be sent without a new check.
     */
    boolean isExactSubscription(String clientId, String topic)
    {
        var topics = clientTopics.get(clientId);
        return topics != null && topics.contains(topic);
    }


    /**
     * Check a message that a client gets only through a wildcard topic filter
     * ({@link OshDeliveryFilter} calls this for each message on a topic that
     * is not in the topics of the client). No subscription changes here.
     * @return true if the handler of the topic allows it, false otherwise
     */
    boolean canDeliverToWildcard(String userId, String clientId, String topic)
    {
        var handler = handlers.get(topic);
        if (handler == null)
            return false;

        try
        {
            return handler.canDeliver(userId, topic);
        }
        catch (RuntimeException e)
        {
            log.error("Cannot check delivery of {} to client {}", topic, clientId, e);
            return false;
        }
    }


    /**
     * The extension stops: undeploy the websocket endpoint. The handler
     * subscriptions and the connections do not change here.
     */
    @Override
    public void extensionStop(ExtensionStopInput extensionStopInput, ExtensionStopOutput extensionStopOutput)
    {
        // stop websocket proxy if enabled
        if (webSocketProxy != null)
        {
            service.getParentHub().getModuleRegistry().waitForModuleType(IHttpServer.class, ModuleState.STARTED)
                .thenAccept(http -> {
                    if (http != null)
                    {
                        log.debug("Websocket proxy servlet undeployed");
                        http.undeployServlet(webSocketProxy);
                        webSocketProxy = null;
                    }
                });
        }
    }


    @Override
    public void registerHandler(String topicPrefix, IMqttHandler handler)
    {
        handlers.put(topicPrefix + "*", handler);
        restoreSubscriptions(handler);
    }


    /**
     * Start the handler subscriptions that clients made before this handler
     * was registered. HiveMQ keeps the HiveMQ subscriptions when a handler
     * module restarts, but the handler learns a topic only through
     * {@code onSubscribe()}.
     * The topics are in {@code clientTopics}: the topics of its clients when
     * it was unregistered, and the session topics that waited for it. Each
     * topic is checked as a new SUBSCRIBE. A topic that is refused is removed
     * from {@code clientTopics} and from HiveMQ.
     */
    void restoreSubscriptions(IMqttHandler handler)
    {
        int restored = 0, dropped = 0;

        for (var entry: clientTopics.entrySet())
        {
            var clientId = entry.getKey();
            var topics = entry.getValue();
            var userId = clientUsers.getOrDefault(clientId, ISecurityManager.ANONYMOUS_USER);

            for (var topic: topics)
            {
                if (handlers.get(topic) != handler)
                    continue;

                try
                {
                    // same check as a new SUBSCRIBE
                    if (isFilter(topic) && !handler.supportsWildcards())
                        throw new InvalidTopicException("Wildcard topic filters are not supported on this topic");

                    handler.onSubscribe(userId, topic, this);
                    restored++;
                    log.debug("Restored subscription of {} to {}", clientId, topic);
                }
                catch (Exception e)
                {
                    // for example, the resource is gone or the user lost the permission
                    log.debug("Cannot restore subscription of {} to {}: {}", clientId, topic, e.getMessage());
                    topics.remove(topic);
                    removeBrokerSubscription(clientId, topic);
                    dropped++;
                }
            }
        }

        if (restored + dropped > 0)
            log.info("Restored {} client subscription(s) for {}, removed {}", restored, handler.getClass().getSimpleName(), dropped);
    }


    /**
     * Remove a HiveMQ subscription of a client, when its handler subscription
     * cannot start again. This is the only place where this class changes a
     * HiveMQ subscription.
     */
    void removeBrokerSubscription(String clientId, String topic)
    {
        Services.subscriptionStore().removeSubscription(clientId, topic)
            .exceptionally(e -> {
                log.warn("Cannot remove subscription of {} to {}", clientId, topic, e);
                return null;
            });
    }


    @Override
    public void unregisterHandler(String topicPrefix, IMqttHandler handler)
    {
        // a handler module stops. onUnsubscribe() is not called: the handler must
        // close its own OSH event bus subscriptions. The topics of the clients stay
        // in clientTopics and in HiveMQ, for restoreSubscriptions(). Until a handler
        // is registered again, a SUBSCRIBE or a PUBLISH on these topics is refused
        handlers.remove(topicPrefix + "*");
    }


    @Override
    public CompletableFuture<Boolean> publish(String topic, ByteBuffer payload)
    {
        return publish(topic, payload, null);
    }


    @Override
    public CompletableFuture<Boolean> publish(String topic, ByteBuffer payload, ByteBuffer correlData)
    {
        // OshDeliveryFilter checks the message for a client that gets it through a wildcard filter
        Publish message = Builders.publish()
            .topic(topic)
            .qos(Qos.AT_LEAST_ONCE)
            .payload(payload)
            .correlationData(correlData)
            .retain(false)
            .build();
        Services.publishService().publish(message);

        // true even if the publish fails
        return CompletableFuture.completedFuture(true);
    }


    @Override
    public @NotNull String getId()
    {
        return OshExtension.class.getCanonicalName();
    }


    @Override
    public @NotNull String getName()
    {
        return "OSH Extension";
    }


    @Override
    public @NotNull String getVersion()
    {
        return "1.0";
    }


    @Override
    public @Nullable String getAuthor()
    {
        return null;
    }


    @Override
    public int getPriority()
    {
        return 1000;
    }


    @Override
    public int getStartPriority()
    {
        return 1000;
    }


    @Override
    public @NotNull ExtensionMain getExtensionMain()
    {
        return this;
    }
}
