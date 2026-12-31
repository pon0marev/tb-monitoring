/**
 * Copyright © 2016-2026 The Thingsboard Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.monitoring.service.transport.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.client.Lwm2mClient;
import org.thingsboard.monitoring.config.transport.Lwm2mTransportMonitoringConfig;
import org.thingsboard.monitoring.config.transport.RpcInfo;
import org.thingsboard.monitoring.config.transport.TransportMonitoringTarget;
import org.thingsboard.monitoring.config.transport.TransportType;
import org.thingsboard.monitoring.data.ServiceFailureException;
import org.thingsboard.monitoring.service.transport.TransportHealthChecker;
import org.thingsboard.server.common.data.device.credentials.lwm2m.LwM2MClientCredential;
import org.thingsboard.server.common.data.device.credentials.lwm2m.LwM2MDeviceCredentials;
import org.thingsboard.server.common.data.device.credentials.lwm2m.PSKClientCredential;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.data.security.DeviceCredentials;

@Service
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
@Slf4j
public class Lwm2mTransportHealthChecker extends TransportHealthChecker<Lwm2mTransportMonitoringConfig> {

    // Not mapped to telemetry in the monitoring profile: reading the mapped /3/0/0 makes ThingsBoard store the value
    // as telemetry, and that extra WS update ends the next check's wait early.
    private static final String READ_RESOURCE_ID = "/3_1.1/0/16";

    private Lwm2mClient lwm2mClient;

    protected Lwm2mTransportHealthChecker(Lwm2mTransportMonitoringConfig config, TransportMonitoringTarget target) {
        super(config, target);
    }

    @Override
    protected void initClient() throws Exception {
        if (lwm2mClient == null || lwm2mClient.getLeshanClient() == null || lwm2mClient.isDestroyed()) {
            DeviceCredentials credentials = target.getDevice().getCredentials();
            String endpoint = credentials.getCredentialsId();
            LwM2MClientCredential clientCredential = JacksonUtil.fromString(credentials.getCredentialsValue(), LwM2MDeviceCredentials.class).getClient();
            lwm2mClient = new Lwm2mClient(target.getBaseUrl(), endpoint, clientCredential instanceof PSKClientCredential psk ? psk : null);
            lwm2mClient.initClient();
            log.debug("Initialized LwM2M client for endpoint '{}'", endpoint);
        }
    }

    @Override
    protected void sendTestPayload(String payload) throws Exception {
        lwm2mClient.send(payload, 0);
    }

    @Override
    protected void checkAccepted() {
        // send() never waits for a server ack (just fires a local Leshan event), so this can't
        // produce a meaningful signal for LwM2M - no-op rather than always reporting "success".
    }

    @Override
    protected String createTestPayload(String testValue, String telemetryKey) {
        // LwM2M payload is the raw value itself (no JSON envelope), so there's no telemetry key
        // to embed here; checkAccepted() is a no-op for LwM2M (see above), so in practice this is
        // only ever invoked by check() with TEST_TELEMETRY_KEY.
        return testValue;
    }

    @Override
    protected void doRpcCheck() throws Exception {
        if (!target.isRpcEnabled()) {
            return;
        }
        RpcInfo rpcInfo = getRpcInfo();
        ObjectNode body = JacksonUtil.newObjectNode();
        body.put("method", "Read");
        body.set("params", JacksonUtil.newObjectNode().put("id", READ_RESOURCE_ID));
        body.put("timeout", getRpcTimeoutMs());

        long start = System.nanoTime();
        JsonNode response;
        try {
            response = tbClient.handleTwoWayDeviceRPCRequest(new DeviceId(target.getDeviceId()), body);
        } catch (Throwable e) {
            throw new ServiceFailureException(rpcInfo, e);
        }
        String value = response == null ? null : response.path("value").asText(null);
        if (value == null || value.isBlank()) {
            String error = response == null ? null : response.path("error").asText(null);
            String detail = error == null ? "returned blank result" : "failed: " + response.path("result").asText("ERROR") + " (" + error + ")";
            throw new ServiceFailureException(rpcInfo, "LwM2M RPC Read of " + READ_RESOURCE_ID + " " + detail);
        }
        reportRpcLatency(System.nanoTime() - start);
    }

    @Override
    protected void destroyClient() throws Exception {
        if (lwm2mClient != null) {
            lwm2mClient.destroy();
            lwm2mClient = null;
        }
    }

    @Override
    protected TransportType getTransportType() {
        return TransportType.LWM2M;
    }

}
