/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2025 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.meshtastic;

import org.meshtastic.proto.MeshProtos;
import org.sensorhub.api.common.SensorHubException;

/**
 * Interface for Meshtastic communication handlers.
 * Implementations encapsulate connection-specific logic (Serial vs BLE).
 */
public interface MeshtasticHandlerInterface {

    /**
     * Fetch the local mesh node ID from the radio during init.
     * @return the node ID string (e.g. "!9ee6f858"), or null if unavailable
     */
    String fetchNodeId() throws SensorHubException;

    /**
     * Start the communication link and begin receiving messages.
     * Called from {@link MeshtasticSensor#doStart()}.
     */
    void start() throws SensorHubException;

    /**
     * Stop the communication link and clean up resources.
     * Called from {@link MeshtasticSensor#doStop()}.
     */
    void stop();

    /**
     * Send a ToRadio protobuf message over the communication link.
     * @return true if sent successfully
     */
    boolean sendMessage(MeshProtos.ToRadio message);
}