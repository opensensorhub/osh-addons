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
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Serial (0x94/0xC3 framed) communication handler for Meshtastic radios.
 */
public class MeshtasticHandlerSerial implements MeshtasticHandlerInterface {

    private static final int START1 = 0x94;
    private static final int START2 = 0xC3;
    private static final String NODE_ID_FORMAT = "!%08x";
    private static final int MAX_RECONNECT_ATTEMPTS = 3;
    private static final long RECONNECT_DELAY_MS = 2000;

    private final MeshtasticSensor sensor;
    private final ICommProvider<?> commProvider;
    private final Logger logger;

    MeshtasticHandlerSerial(MeshtasticSensor sensor, ICommProvider<?> commProvider) {
        this.sensor = sensor;
        this.commProvider = commProvider;
        this.logger = sensor.getLogger();
    }

    @Override
    public String fetchNodeId() throws SensorHubException {
        ExecutorService fetchExecutor = Executors.newSingleThreadExecutor();
        try {
            commProvider.start();
            Thread.sleep(100);
            sendMessage(MeshProtos.ToRadio.newBuilder()
                    .setWantConfigId(newConfigId()).build());

            Future<String> future = fetchExecutor.submit(() -> {
                try (InputStream in = commProvider.getInputStream()) {
                    while (!Thread.currentThread().isInterrupted()) {
                        if (!findStartOfPacket(in)) continue;
                        int length = readPacketLength(in);
                        if (length <= 0 || length > 512) continue;
                        byte[] payload = readPayload(in, length);
                        if (payload.length == 0) continue;
                        MeshProtos.FromRadio msg = MeshProtos.FromRadio.parseFrom(payload);
                        if (msg.hasMyInfo()) {
                            long nodeNum = Integer.toUnsignedLong(msg.getMyInfo().getMyNodeNum());
                            return String.format(NODE_ID_FORMAT, nodeNum);
                        }
                    }
                }
                return null;
            });

            return future.get(5, TimeUnit.SECONDS);

        } catch (TimeoutException e) {
            logger.warn("Timed out waiting for radio node ID, falling back to serial number");
        } catch (SensorHubException e) {
            throw e;
        } catch (Exception e) {
            logger.warn("Could not fetch radio node ID: {}", e.getMessage());
        } finally {
            fetchExecutor.shutdownNow();
            try { commProvider.stop(); } catch (Exception ignored) {}
        }
        return null;
    }

    @Override
    public void start() throws SensorHubException {
        commProvider.start();
        try { Thread.sleep(100); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SensorHubException("Thread interrupted while starting comm provider", e);
        }

        sendMessage(MeshProtos.ToRadio.newBuilder().setWantConfigId(newConfigId()).build());

        sensor.startProcessing(this::processWithReconnect);
    }

    @Override
    public void stop() {
        if (commProvider != null) {
            try { commProvider.stop(); } catch (Exception ignored) {}
        }
    }

    @Override
    public boolean sendMessage(MeshProtos.ToRadio message) {
        byte[] bytes = message.toByteArray();
        try {
            OutputStream os = commProvider.getOutputStream();
            byte[] header = new byte[]{
                    (byte) START1, (byte) START2,
                    (byte) ((bytes.length >> 8) & 0xFF),
                    (byte) (bytes.length & 0xFF)
            };
            os.write(header);
            os.write(bytes);
            os.flush();
            return true;
        } catch (Exception e) {
            logger.error("Failed to send message", e);
            return false;
        }
    }

    // ========================= SERIAL STREAM PROCESSING =========================

    private void processWithReconnect() {
        while (sensor.isProcessing.get()) {
            try (InputStream in = commProvider.getInputStream()) {
                if (in == null) {
                    logger.warn("Serial port input stream is null — attempting reconnect");
                    if (!attemptReconnect()) {
                        logger.error("Serial reconnection failed — check that the port name is correct and the device is connected");
                        sensor.reportError("Serial port unavailable — verify comm provider settings", null);
                        return;
                    }
                    continue;
                }
                processSerialStream(in);

                // If processSerialStream returned normally (EOF / stream ended) while still processing, try reconnect
                if (sensor.isProcessing.get()) {
                    logger.warn("Serial stream ended unexpectedly — attempting reconnect");
                    if (!attemptReconnect()) {
                        sensor.reportError("Serial device disconnected and reconnection failed", null);
                        return;
                    }
                }
            } catch (Exception e) {
                if (!sensor.isProcessing.get()) break;
                logger.warn("Serial connection lost: {}", e.getMessage());
                if (!attemptReconnect()) {
                    sensor.reportError("Serial device disconnected and reconnection failed", e);
                    return;
                }
            }
        }
    }

    private void processSerialStream(InputStream in) {
        while (sensor.isProcessing.get()) {
            try {
                processNextSerialPacket(in);
            } catch (Exception e) {
                if (!sensor.isProcessing.get() && e instanceof IllegalArgumentException
                        && e.getMessage() != null && e.getMessage().contains("EBADF")) {
                    logger.debug("Serial port closed during shutdown (EBADF).");
                    return;
                }
                logger.warn("Serial read error — connection may be lost: {}", e.getMessage());
                return;
            }
        }
    }

    private boolean attemptReconnect() {
        for (int attempt = 1; attempt <= MAX_RECONNECT_ATTEMPTS; attempt++) {
            if (!sensor.isProcessing.get()) return false;

            logger.info("Serial reconnect attempt {}/{}", attempt, MAX_RECONNECT_ATTEMPTS);
            try {
                try { commProvider.stop(); } catch (Exception ignored) {}
                Thread.sleep(RECONNECT_DELAY_MS);

                commProvider.start();
                Thread.sleep(100);

                InputStream test = commProvider.getInputStream();
                if (test != null) {
                    sendMessage(MeshProtos.ToRadio.newBuilder().setWantConfigId(newConfigId()).build());
                    logger.info("Serial reconnection successful");
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                logger.warn("Serial reconnect attempt {} failed: {}", attempt, e.getMessage());
            }
        }
        logger.error("Serial reconnection failed after {} attempts", MAX_RECONNECT_ATTEMPTS);
        return false;
    }

    private void processNextSerialPacket(InputStream in) throws IOException {
        if (!findStartOfPacket(in)) return;

        int length = readPacketLength(in);
        if (length <= 0 || length > 512) {
            logger.info("Invalid length, resyncing...");
            return;
        }

        byte[] payload = readPayload(in, length);
        if (payload.length == 0) {
            logger.info("Truncated packet, resyncing...");
            return;
        }

        sensor.parseProtobuf(payload);
    }

    // ========================= SERIAL HELPERS =========================

    private boolean findStartOfPacket(InputStream in) throws IOException {
        int b;
        do {
            b = in.read();
            if (b == -1) return false;
        } while (b != START1);

        b = in.read();
        if (b != START2) {
            logger.warn("Invalid header");
            return false;
        }
        return true;
    }

    private int readPacketLength(InputStream in) throws IOException {
        int lenMSB = in.read();
        int lenLSB = in.read();
        if (lenMSB == -1 || lenLSB == -1) return -1;
        return ((lenMSB & 0xFF) << 8 | (lenLSB & 0xFF));
    }

    private byte[] readPayload(InputStream in, int length) throws IOException {
        byte[] payload = new byte[length];
        int read = 0;
        while (read < length) {
            int r = in.read(payload, read, length - read);
            if (r == -1) return new byte[0];
            read += r;
        }
        return payload;
    }

    private static int newConfigId() {
        return (int) (Math.random() * Integer.MAX_VALUE) + 1;
    }
}