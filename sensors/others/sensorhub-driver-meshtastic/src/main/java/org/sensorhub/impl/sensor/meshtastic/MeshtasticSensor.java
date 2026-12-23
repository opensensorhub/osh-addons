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
import org.sensorhub.api.comm.ICommProvider;
import org.sensorhub.api.common.SensorHubException;
import org.sensorhub.impl.sensor.AbstractSensorModule;
import org.vast.ogc.om.MovingFeature;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Driver implementation for Meshtastic radios.
 * <p>
 * Supports two connection modes:
 * <ul>
 *   <li><b>Serial</b> — via any ICommProvider (e.g., JSSC). Uses 0x94/0xC3 framed packets.</li>
 *   <li><b>BLE</b> — via BleCommProvider. The driver performs GATT operations directly
 *       on the Meshtastic BLE service (no stream framing needed).</li>
 * </ul>
 * Connection-specific logic is delegated to {@link MeshtasticHandlerInterface} implementations.
 */
public class MeshtasticSensor extends AbstractSensorModule<Config> {
    static final String UID_PREFIX = "urn:osh:sensor:georobotix:meshtastic";
    static final String XML_PREFIX = "meshtastic";
    private static final String NODE_ID_FORMAT = "!%08x";

    String localMeshNodeId = null;

    private ICommProvider<?> commProvider;
    private MeshtasticHandlerInterface commHandler;
    private ExecutorService executor = Executors.newSingleThreadExecutor();
    AtomicBoolean isProcessing = new AtomicBoolean(false);

    // Port-number-to-output mapping
    final Map<Integer, MeshtasticOutputInterface> outputs = new HashMap<>();

    MeshtasticOutputTextMessage textOutput;
    MeshtasticOutputPosition posOutput;
    MeshtasticOutputNodeInfo nodeInfoOutput;
    MeshtasticOutputGeneric genericOutput;

    MeshtasticControlTextMessage meshtasticControlTextMessage;


    @Override
    public void doInit() throws SensorHubException {
        super.doInit();

        // Determine Communication Module
        // Currently supported OSH Comm modules are sensorhub-comm-jssc and sensorhub-comm-SimpleJavaBLE
        if (config.commSettings != null) {
            commProvider = (ICommProvider<?>) getParentHub().getModuleRegistry().loadSubModule(config.commSettings, true);

            // Create the appropriate comm handler based on config
            if (config.bleConnection) {
                commHandler = new MeshtasticHandlerBLE(this, commProvider);
            } else {
                commHandler = new MeshtasticHandlerSerial(this, commProvider);
            }

            localMeshNodeId = commHandler.fetchNodeId();
        }

        String id;
        if (config.serialNumber != null && !config.serialNumber.isBlank()) {
            id = config.serialNumber;
        } else if (localMeshNodeId != null) {
            id = localMeshNodeId;
        } else {
            throw new SensorHubException("Could not determine radio node ID — check comm settings and ensure the radio is connected");
        }
        generateUniqueID(UID_PREFIX, id);
        generateXmlID(XML_PREFIX, id);

        // Initialize Outputs
        textOutput = new MeshtasticOutputTextMessage(this);
        addOutput(textOutput, false);
        textOutput.doInit();

        posOutput = new MeshtasticOutputPosition(this);
        addOutput(posOutput, false);
        posOutput.doInit();

        nodeInfoOutput = new MeshtasticOutputNodeInfo(this);
        addOutput(nodeInfoOutput, false);
        nodeInfoOutput.doInit();

        genericOutput = new MeshtasticOutputGeneric(this);
        addOutput(genericOutput, false);
        genericOutput.doInit();

        // Register port-number-to-output mappings
        outputs.put(1, textOutput);     // TEXT
        outputs.put(3, posOutput);      // POSITION
        outputs.put(4, nodeInfoOutput); // NODE INFO (USER)

        // Initialize Text Message Control
        meshtasticControlTextMessage = new MeshtasticControlTextMessage(this);
        addControlInput(meshtasticControlTextMessage);
    }

    @Override
    public void doStart() throws SensorHubException {
        super.doStart();

        if (commHandler == null) {
            throw new SensorHubException("No communication provider configured");
        }

        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            executor = Executors.newSingleThreadExecutor();
        }

        commHandler.start();
    }

    @Override
    public void doStop() throws SensorHubException {
        super.doStop();

        isProcessing.set(false);

        if (commHandler != null) {
            commHandler.stop();
        }

        if (executor != null) {
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    getLogger().warn("Executor did not terminate cleanly");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isConnected() {
        return commProvider != null && commProvider.isInitialized();
    }

    // ========================= PACKET HANDLING =========================

    void handlePacket(MeshProtos.MeshPacket packet) {
        if (packet.hasDecoded()) {
            MeshProtos.Data data = packet.getDecoded();
            int portVal = data.getPortnumValue();

            MeshtasticOutputInterface output = outputs.get(portVal);

            if (output != null) {
                output.setData(packet, data.getPayload());
            } else {
                genericOutput.setData(packet, null);
            }
        }
    }

    // ========================= PROTOBUF PARSING =========================

    void parseProtobuf(byte[] payload) {
        try {
            MeshProtos.FromRadio msg = MeshProtos.FromRadio.parseFrom(payload);
            if (msg.hasMyInfo()) {
                handleMyInfo(msg.getMyInfo());
            }
            if (msg.hasPacket()) {
                handlePacket(msg.getPacket());
            }
        } catch (Exception e) {
            getLogger().error("Invalid protobuf: {} ", e.getMessage());
        }
    }

    private void handleMyInfo(MeshProtos.MyNodeInfo myInfo) {
        long nodeNum = Integer.toUnsignedLong(myInfo.getMyNodeNum());
        localMeshNodeId = String.format(NODE_ID_FORMAT, nodeNum);
        getLogger().info("Connected to Meshtastic radio: node ID = {}", localMeshNodeId);
    }

    // ========================= SEND MESSAGE =========================

    public boolean sendMessage(MeshProtos.ToRadio message) {
        if (commHandler == null) {
            getLogger().error("Cannot send message — no comm handler initialized");
            return false;
        }
        return commHandler.sendMessage(message);
    }

    // ========================= PROCESSING LIFECYCLE =========================

    void startProcessing(Runnable processingTask) {
        if (isProcessing.get()) return;

        executor.execute(() -> {
            isProcessing.set(true);
            try {
                processingTask.run();
            } catch (Exception e) {
                getLogger().debug("Processing ended: {}", e.getMessage());
            } finally {
                isProcessing.set(false);
            }
        });
    }

    // ========================= FOI MANAGEMENT =========================

    String addFoi(String meshNodeId) {
        String foiUID = UID_PREFIX + ":foi:" + meshNodeId;

        if (!foiMap.containsKey(foiUID)) {
            MovingFeature foi = new MovingFeature();
            foi.setId(meshNodeId);
            foi.setUniqueIdentifier(foiUID);
            foi.setName(meshNodeId);
            foi.setDescription("meshtastic Node " + meshNodeId);
            addFoi(foi);
            getLogger().debug("New meshtastic Node added as FOI: {}", foiUID);
        }

        return foiUID;
    }
}