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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import org.sensorhub.api.comm.mqtt.IMqttServer;
import org.sensorhub.api.common.SensorHubException;
import org.sensorhub.api.security.ITokenValidator;
import org.sensorhub.impl.module.AbstractModule;
import com.google.common.io.ByteStreams;
import com.hivemq.configuration.service.InternalConfigurations;
import com.hivemq.embedded.EmbeddedHiveMQ;
import com.hivemq.embedded.EmbeddedHiveMQBuilder;
import com.hivemq.migration.meta.PersistenceType;


/**
 * <p>
 * MQTT service implementation based on an embedded HiveMQ server
 * </p>
 *
 * @author Alex Robin
 * @since Apr 14, 2021
 */
public class MqttServer extends AbstractModule<MqttServerConfig> implements IMqttServer
{
    private static final String CONFIG_FILE_NAME = "config.xml";
    
    static final Pattern WILDCARDS_DISABLED = Pattern.compile(
        "<wildcard-subscriptions>\\s*<enabled>\\s*false\\s*</enabled>");
    
    EmbeddedHiveMQ hiveMQ;
    OshExtension oshExtension;
    volatile ITokenValidator tokenValidator;
    
    
    @Override
    protected void doStart() throws SensorHubException
    {
        // token login needs the token validator that the OAuth module registers.
        // The security manager waits up to 10 s for it
        tokenValidator = null;
        if (config.tokenAuth != null && config.tokenAuth.enabled)
        {
            try
            {
                // tell the user that the module waits, and is not stuck
                reportStatus("Token login is on: waiting for the OAuth module to check tokens (up to 10 s)");
                tokenValidator = getParentHub().getSecurityManager().getTokenValidator();
                clearStatus();
            }
            catch (IllegalStateException e)
            {
                throw new SensorHubException(OshAuthenticator.NO_TOKEN_VALIDATOR_MSG, e);
            }
        }
        
        oshExtension = new OshExtension(getParentHub(), this);
        
        // if config is not provided, create config folder
        File configFolder = new File(config.configFolder);
        if (!configFolder.exists())
            configFolder.mkdirs();
        
        // if no config was provided, copy default config
        // an existing config is never changed
        File configFile = new File(configFolder, CONFIG_FILE_NAME);
        if (!configFile.exists())
        {
            try (var outFile = new FileOutputStream(configFile))
            {
                var defaultConfig = getClass().getResourceAsStream(CONFIG_FILE_NAME);
                ByteStreams.copy(defaultConfig, outFile);
            }
            catch (IOException e)
            {
                throw new SensorHubException("Error creating config file", e);
            }
        }
        else if (wildcardsDisabled(configFile.toPath()))
        {
            getLogger().warn("Wildcard subscriptions are disabled in {}. "
                + "Set <wildcard-subscriptions><enabled>true</enabled> to allow them.", configFile);
        }
        
        // init embedded HiveMQ server
        EmbeddedHiveMQBuilder hiveMqBuilder = EmbeddedHiveMQ.builder()
            .withConfigurationFolder(Path.of(config.configFolder))
            .withDataFolder(Path.of(config.dataFolder))
            .withExtensionsFolder(Path.of(config.configFolder))
            .withEmbeddedExtension(oshExtension);
        
        try
        {
            this.hiveMQ = hiveMqBuilder.build();
            InternalConfigurations.PAYLOAD_PERSISTENCE_TYPE.set(PersistenceType.FILE);
            InternalConfigurations.RETAINED_MESSAGE_PERSISTENCE_TYPE.set(PersistenceType.FILE);
            hiveMQ.start().join();
        }
        catch (final Exception e)
        {
            throw new SensorHubException("Cannot start embedded HiveMQ server", e);
        }

        // HiveMQ starts also if the extension failed, and then accepts all
        // clients without a login check: do not leave the server open
        if (!oshExtension.started)
        {
            try
            {
                hiveMQ.close();
            }
            catch (Exception e)
            {
                getLogger().error("Error closing embedded HiveMQ server", e);
            }
            hiveMQ = null;
            throw new SensorHubException("The MQTT server is stopped: its login check did not start (see the HiveMQ error in the log)");
        }
    }
    
    
    static boolean wildcardsDisabled(Path file)
    {
        try
        {
            return WILDCARDS_DISABLED.matcher(Files.readString(file, StandardCharsets.UTF_8)).find();
        }
        catch (IOException e)
        {
            return false;
        }
    }
    
    
    @Override
    protected void doStop() throws SensorHubException
    {
        if (hiveMQ != null)
        {
            try
            {
                hiveMQ.close();
                hiveMQ = null;
            }
            catch (Exception e)
            {
                throw new SensorHubException("Error closing embedded HiveMQ server", e);
            }
            finally
            {
                // The OAuth module can call the disconnect method of this extension
                // after the stop, when a token expires: it then has nothing to close
                oshExtension.started = false;
            }
        }
    }
    
    
    @Override
    public void registerHandler(String topicPrefix, IMqttHandler handler)
    {
        oshExtension.registerHandler(topicPrefix, handler);
    }
    
    
    @Override
    public void unregisterHandler(String topicPrefix, IMqttHandler handler)
    {
        oshExtension.unregisterHandler(topicPrefix, handler);
    }
    
    
    @Override
    public CompletableFuture<Boolean> publish(String topic, ByteBuffer payload)
    {
        return oshExtension.publish(topic, payload);
    }


    @Override
    public CompletableFuture<Boolean> publish(String topic, ByteBuffer payload, ByteBuffer correlData)
    {
        return oshExtension.publish(topic, payload, correlData);
    }
}
