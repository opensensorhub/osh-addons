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

import com.botts.impl.comm.simplejavable.BleCommProvider;
import org.meshtastic.proto.MeshProtos;
import org.simplejavable.BluetoothUUID;
import org.simplejavable.Peripheral;
import org.sensorhub.api.comm.ICommProvider;
import org.sensorhub.api.common.SensorHubException;
import org.slf4j.Logger;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BLE GATT communication handler for Meshtastic radios.
 */
public class MeshtasticHandlerBLE implements MeshtasticHandlerInterface {

    private static final String MESH_SERVICE_UUID   = "6ba1b218-15a8-461f-9fa8-5dcae273eafd";
    private static final String MESH_TORADIO_UUID   = "f75c76d2-129e-4dad-a1dd-7866124401e7";
    private static final String MESH_FROMRADIO_UUID = "2c55e69e-4993-11ed-b878-0242ac120002";
    private static final String MESH_FROMNUM_UUID   = "ed9da18c-a800-4f66-a670-aa7547e34453";
    private static final String NODE_ID_FORMAT = "!%08x";

    private final MeshtasticSensor sensor;
    private final ICommProvider<?> commProvider;
    private final Logger logger;

    private Peripheral blePeripheral;
    private BluetoothUUID bleSvcUuid;
    private BluetoothUUID bleToRadioUuid;
    private BluetoothUUID bleFromRadioUuid;
    private BluetoothUUID bleFromNumUuid;
    private static final int MAX_RECONNECT_ATTEMPTS = 3;
    private static final long RECONNECT_DELAY_MS = 2000;

    private final AtomicBoolean bleReaderRunning = new AtomicBoolean(false);
    private final LinkedBlockingQueue<byte[]> bleMessageQueue = new LinkedBlockingQueue<>();
    private Thread bleReaderThread;
    private final Object bleReadSignal = new Object();

    MeshtasticHandlerBLE(MeshtasticSensor sensor, ICommProvider<?> commProvider) {
        this.sensor = sensor;
        this.commProvider = commProvider;
        this.logger = sensor.getLogger();
    }

    @Override
    public String fetchNodeId() throws SensorHubException {
        for (int attempt = 1; attempt <= 3; attempt++) {
            String result = attemptFetchNodeId(attempt);
            if (result != null) return result;

            try { commProvider.stop(); } catch (Exception ignored) {}
            try { Thread.sleep(1000); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }

    private String attemptFetchNodeId(int attempt) {
        try {
            commProvider.start();
            Thread.sleep(500);

            Peripheral p = ((BleCommProvider) commProvider).getPeripheral();
            if (p == null) return null;

            BluetoothUUID svc = new BluetoothUUID(MESH_SERVICE_UUID);
            BluetoothUUID toRadio = new BluetoothUUID(MESH_TORADIO_UUID);
            BluetoothUUID fromRadio = new BluetoothUUID(MESH_FROMRADIO_UUID);
            BluetoothUUID fromNum = new BluetoothUUID(MESH_FROMNUM_UUID);

            p.notify(svc, fromNum, data -> {});
            logger.debug("BLE fetchNodeId (attempt {}): subscribed to fromNum", attempt);
            Thread.sleep(200);

            int configId = newConfigId();
            byte[] handshake = MeshProtos.ToRadio.newBuilder()
                    .setWantConfigId(configId)
                    .build().toByteArray();
            p.writeRequest(svc, toRadio, handshake);
            logger.debug("BLE fetchNodeId (attempt {}): sent startConfig (configId={})", attempt, configId);

            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                byte[] data = p.read(svc, fromRadio);
                if (data == null || data.length == 0) {
                    Thread.sleep(100);
                    continue;
                }
                logger.debug("BLE fetchNodeId: read {} bytes", data.length);
                MeshProtos.FromRadio msg = MeshProtos.FromRadio.parseFrom(data);
                if (msg.hasMyInfo()) {
                    long nodeNum = Integer.toUnsignedLong(msg.getMyInfo().getMyNodeNum());
                    String nodeId = String.format(NODE_ID_FORMAT, nodeNum);
                    logger.info("BLE: fetched node ID = {}", nodeId);
                    int drained = 0;
                    while (true) {
                        byte[] extra = p.read(svc, fromRadio);
                        if (extra == null || extra.length == 0) break;
                        drained++;
                    }
                    logger.debug("BLE fetchNodeId: drained {} additional config messages", drained);
                    try { p.unsubscribe(svc, fromNum); } catch (Exception ignored) {}
                    return nodeId;
                }
            }
            logger.warn("BLE fetchNodeId (attempt {}): timed out", attempt);
        } catch (Exception e) {
            logger.warn("BLE fetchNodeId (attempt {}): {}", attempt, e.getMessage());
        }
        return null;
    }

    @Override
    public void start() throws SensorHubException {
        if (!(commProvider instanceof BleCommProvider)) {
            throw new SensorHubException("BLE connection is enabled but the comm provider is not a BLE provider");
        }

        Peripheral existing = ((BleCommProvider) commProvider).getPeripheral();
        if (existing == null) {
            commProvider.start();
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SensorHubException("Thread interrupted while starting comm provider", e);
            }
        } else {
            logger.info("Reusing existing BLE connection");
        }

        initBle();

        sendMessage(MeshProtos.ToRadio.newBuilder().setWantConfigId(newConfigId()).build());

        sensor.startProcessing(this::processBleMessages);
    }

    @Override
    public void stop() {
        cleanupBle();

        if (commProvider != null) {
            try { commProvider.stop(); } catch (Exception ignored) {}
        }
    }

    @Override
    public boolean sendMessage(MeshProtos.ToRadio message) {
        byte[] bytes = message.toByteArray();
        try {
            blePeripheral.writeRequest(bleSvcUuid, bleToRadioUuid, bytes);
            return true;
        } catch (Exception e) {
            logger.error("Failed to send BLE message", e);
            return false;
        }
    }

    // ========================= BLE SETUP/TEARDOWN =========================

    private void initBle() throws SensorHubException {
        blePeripheral = ((BleCommProvider) commProvider).getPeripheral();
        if (blePeripheral == null) {
            throw new SensorHubException("BLE peripheral is not connected");
        }

        bleSvcUuid = new BluetoothUUID(MESH_SERVICE_UUID);
        bleToRadioUuid = new BluetoothUUID(MESH_TORADIO_UUID);
        bleFromRadioUuid = new BluetoothUUID(MESH_FROMRADIO_UUID);
        bleFromNumUuid = new BluetoothUUID(MESH_FROMNUM_UUID);

        bleMessageQueue.clear();
        bleReaderRunning.set(true);
        bleReaderThread = new Thread(this::bleReaderLoop, "Mesh-BLE-reader");
        bleReaderThread.setDaemon(true);
        bleReaderThread.start();

        blePeripheral.notify(bleSvcUuid, bleFromNumUuid, data -> {
            logger.trace("BLE fromNum notification received");
            synchronized (bleReadSignal) {
                bleReadSignal.notifyAll();
            }
        });
        logger.info("BLE GATT initialized — subscribed to Meshtastic notifications");
    }

    private void cleanupBle() {
        bleReaderRunning.set(false);
        if (blePeripheral != null && bleSvcUuid != null && bleFromNumUuid != null) {
            try {
                blePeripheral.unsubscribe(bleSvcUuid, bleFromNumUuid);
            } catch (Exception e) {
                logger.debug("Error unsubscribing BLE notifications: {}", e.getMessage());
            }
        }

        synchronized (bleReadSignal) {
            bleReadSignal.notifyAll();
        }
        if (bleReaderThread != null) {
            bleReaderThread.interrupt();
            try { bleReaderThread.join(2000); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        blePeripheral = null;
        bleMessageQueue.clear();
    }

    // ========================= BLE READ/WRITE =========================

    private void bleReaderLoop() {
        logger.debug("BLE reader thread started");
        int consecutiveErrors = 0;

        while (bleReaderRunning.get() && !Thread.currentThread().isInterrupted()) {
            try {
                int count = drainFromRadio();
                if (count > 0) {
                    consecutiveErrors = 0;
                } else {
                    synchronized (bleReadSignal) {
                        bleReadSignal.wait(200);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (!bleReaderRunning.get()) break;

                consecutiveErrors++;
                logger.warn("BLE reader error ({}/{}): {}", consecutiveErrors, MAX_RECONNECT_ATTEMPTS, e.getMessage());

                if (consecutiveErrors >= MAX_RECONNECT_ATTEMPTS) {
                    if (!attemptReconnect()) {
                        logger.error("BLE reconnection failed after {} attempts — stopping driver", MAX_RECONNECT_ATTEMPTS);
                        bleReaderRunning.set(false);
                        sensor.isProcessing.set(false);
                        sensor.reportError("BLE device disconnected and reconnection failed", e);
                        break;
                    }
                    consecutiveErrors = 0;
                } else {
                    try { Thread.sleep(500); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        logger.debug("BLE reader thread stopped");
    }

    private boolean attemptReconnect() {
        logger.info("Attempting BLE reconnection...");
        cleanupBle();

        for (int attempt = 1; attempt <= MAX_RECONNECT_ATTEMPTS; attempt++) {
            try {
                logger.info("BLE reconnect attempt {}/{}", attempt, MAX_RECONNECT_ATTEMPTS);
                try { commProvider.stop(); } catch (Exception ignored) {}
                Thread.sleep(RECONNECT_DELAY_MS);

                commProvider.start();
                Thread.sleep(500);

                initBle();

                int configId = newConfigId();
                sendMessage(MeshProtos.ToRadio.newBuilder().setWantConfigId(configId).build());

                logger.info("BLE reconnection successful");
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                logger.warn("BLE reconnect attempt {} failed: {}", attempt, e.getMessage());
                cleanupBle();
            }
        }
        return false;
    }

    private int drainFromRadio() {
        if (blePeripheral == null) return 0;
        int count = 0;
        try {
            while (true) {
                byte[] data = blePeripheral.read(bleSvcUuid, bleFromRadioUuid);
                if (data == null || data.length == 0) break;
                logger.trace("BLE read: {} bytes from fromRadio", data.length);
                bleMessageQueue.offer(data);
                count++;
            }
        } catch (Exception e) {
            logger.debug("BLE drainFromRadio ended: {}", e.getMessage());
        }
        if (count > 0) {
            logger.debug("BLE drained {} messages from fromRadio", count);
        }
        return count;
    }

    private void processBleMessages() {
        while (sensor.isProcessing.get()) {
            try {
                byte[] payload = bleMessageQueue.poll(500, TimeUnit.MILLISECONDS);
                if (payload == null) continue;
                sensor.parseProtobuf(payload);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static int newConfigId() {
        return (int) (Math.random() * Integer.MAX_VALUE) + 1;
    }
}