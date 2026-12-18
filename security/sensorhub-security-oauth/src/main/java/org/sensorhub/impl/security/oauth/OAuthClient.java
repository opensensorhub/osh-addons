/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.
 
Copyright (C) 2012-2016 Sensia Software LLC. All Rights Reserved.
 
******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.security.oauth;

import org.eclipse.jetty.security.SecurityHandler;
import org.sensorhub.api.common.SensorHubException;
import org.sensorhub.api.service.IHttpServer;
import org.sensorhub.impl.module.AbstractModule;
import org.sensorhub.impl.service.HttpServer;
import org.sensorhub.impl.service.HttpServerConfig;


/**
 * <p>
 * OAuth Client module relying on Apache Oltu library
 * </p>
 *
 * @author Alex Robin
 * @since Nov 29, 2016
 */
public class OAuthClient extends AbstractModule<OAuthClientConfig>
{
    OAuthAuthenticator authenticator;
    
    
    @Override
    public void setConfiguration(OAuthClientConfig config)
    {
        super.setConfiguration(config);
    }
    
    
    @Override
    protected void doStart() throws SensorHubException
    {
        // retrieve HTTP server config and base URL
        var httpServer = getParentHub().getModuleRegistry().getModuleByType(IHttpServer.class);
        if (httpServer == null)
            throw new SensorHubException("No HTTP server module configured");
        var callbackBaseUrl = httpServer.getServerBaseUrl();
        var httpConfig = (HttpServerConfig)httpServer.getConfiguration();
        
        authenticator = new OAuthAuthenticator(
            config,
            callbackBaseUrl,
            httpConfig.enableCORS,
            getParentHub().getSecurityManager(),
            getLogger());
        
        // The HTTP server configures the authenticator only when the HTTP server starts.
        // On a restart of this module, configure the new authenticator here, else HTTP
        // logins fail until the node restarts
        if (httpServer instanceof HttpServer http && http.getServletHandler() != null)
        {
            SecurityHandler securityHandler = http.getServletHandler().getSecurityHandler();
            if (securityHandler != null && securityHandler.getLoginService() != null)
                authenticator.setConfiguration(securityHandler);
        }
        
        var securityMgr = getParentHub().getSecurityManager();
        securityMgr.registerAuthenticator(authenticator);
        securityMgr.registerTokenValidator(authenticator);
    }


    @Override
    protected void doStop() throws SensorHubException
    {
        if (authenticator != null)
        {
            // HTTP and the other protocols (for example MQTT) then have no
            // token check. A role that the start did not register is skipped
            var securityMgr = getParentHub().getSecurityManager();
            try
            {
                securityMgr.unregisterTokenValidator(authenticator);
            }
            catch (IllegalStateException e)
            {
                // not registered
            }
            try
            {
                securityMgr.unregisterAuthenticator(authenticator);
            }
            catch (IllegalStateException e)
            {
                // not registered
            }
        }
        this.authenticator = null;
    }


    @Override
    public void cleanup() throws SensorHubException
    {
    }
}
