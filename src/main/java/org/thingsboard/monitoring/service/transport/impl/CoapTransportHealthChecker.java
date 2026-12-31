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
import com.google.common.annotations.VisibleForTesting;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapHandler;
import org.eclipse.californium.core.CoapObserveRelation;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.coap.CoAP;
import org.eclipse.californium.core.coap.MediaTypeRegistry;
import org.eclipse.californium.elements.config.SystemConfig;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.config.transport.CoapTransportMonitoringConfig;
import org.thingsboard.monitoring.config.transport.TransportMonitoringTarget;
import org.thingsboard.monitoring.config.transport.TransportType;
import org.thingsboard.monitoring.service.transport.TransportHealthChecker;

import java.io.IOException;

@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
@Slf4j
public class CoapTransportHealthChecker extends TransportHealthChecker<CoapTransportMonitoringConfig> {

    static {
        SystemConfig.register();
    }

    private CoapClient coapClient;
    @VisibleForTesting
    CoapClient rpcCoapClient;
    @VisibleForTesting
    CoapObserveRelation rpcObserveRelation;

    protected CoapTransportHealthChecker(CoapTransportMonitoringConfig config, TransportMonitoringTarget target) {
        super(config, target);
    }

    @Override
    protected void initClient() throws Exception {
        if (coapClient == null) {
            String accessToken = target.getDevice().getCredentials().getCredentialsId();
            String uri = target.getBaseUrl() + "/api/v1/" + accessToken + "/telemetry";
            coapClient = new CoapClient(uri);
            coapClient.setTimeout((long) config.getRequestTimeoutMs());
            log.debug("Initialized CoAP client for {}", target.getBaseUrl());
        }
    }

    @Override
    protected void initRpc() throws Exception {
        if (rpcObserveRelation == null) {
            String accessToken = target.getDevice().getCredentials().getCredentialsId();
            String rpcUri = target.getBaseUrl() + "/api/v1/" + accessToken + "/rpc";
            if (rpcCoapClient == null) {
                rpcCoapClient = new CoapClient(rpcUri);
                rpcCoapClient.setTimeout((long) config.getRequestTimeoutMs());
            }
            // Wait for the server to acknowledge the observation: the RPC is sent right after, and one that arrives
            // before the observation is registered is not delivered (it is not persisted) and ends in a timeout.
            CoapObserveRelation relation = rpcCoapClient.observeAndWait(new CoapHandler() {
                @Override
                public void onLoad(CoapResponse response) {
                    handleRpcNotification(response);
                }

                @Override
                public void onError() {
                    // A later observe failure surfaces indirectly: doRpcCheck()'s
                    // server-side RPC send will time out without an echo from this
                    // device, which is the actual signal we want to report.
                    log.debug("CoAP RPC observe failed");
                }
            });
            if (relation.isCanceled()) {
                relation.reactiveCancel();
                throw new IOException("CoAP RPC observe was not acknowledged within " + config.getRequestTimeoutMs() + " ms");
            }
            rpcObserveRelation = relation;
            log.debug("Started CoAP RPC observe on {}", target.getBaseUrl());
        }
    }

    @VisibleForTesting
    void handleRpcNotification(CoapResponse response) {
        try {
            String body = response == null ? null : response.getResponseText();
            if (body == null || body.isEmpty()) {
                return;
            }
            JsonNode rpc = JacksonUtil.toJsonNode(body);
            JsonNode idNode = rpc == null ? null : rpc.get("id");
            if (idNode == null || !idNode.isNumber()) {
                log.debug("CoAP RPC notification missing or non-numeric id: {}", body);
                return;
            }
            log.debug("CoAP RPC notification received, id={}", idNode.asLong());
            JsonNode params = rpc.get("params");
            String accessToken = target.getDevice().getCredentials().getCredentialsId();
            String responseUri = target.getBaseUrl() + "/api/v1/" + accessToken + "/rpc/" + idNode.asLong();
            String payload = params == null ? "{}" : JacksonUtil.toString(params);
            postRpcResponse(responseUri, payload);
        } catch (Exception e) {
            log.warn("CoAP RPC echo failed: {}", e.getMessage());
        }
    }

    // Called from the observe callback on Californium's endpoint thread, which also has to send the request,
    // so the post must be async: a blocking one only goes out after its own timeout, once the RPC has expired.
    @VisibleForTesting
    void postRpcResponse(String uri, String payload) {
        CoapClient client = new CoapClient(uri);
        String rpcId = uri.substring(uri.lastIndexOf('/') + 1);
        client.post(new CoapHandler() {
            @Override
            public void onLoad(CoapResponse response) {
                log.debug("CoAP RPC echo id={} answered {}", rpcId, response.getCode());
                client.shutdown();
            }

            @Override
            public void onError() {
                log.debug("CoAP RPC echo post failed, id={}", rpcId);
                client.shutdown();
            }
        }, payload, MediaTypeRegistry.APPLICATION_JSON);
    }

    @Override
    protected void sendTestPayload(String payload) throws Exception {
        try {
            CoapResponse response = coapClient.post(payload, MediaTypeRegistry.APPLICATION_JSON);
            if (response == null) {
                throw new IOException("No response from the CoAP transport within the request timeout");
            }
            if (response.getCode().codeClass != CoAP.CodeClass.SUCCESS_RESPONSE.value) {
                throw new IOException("COAP client didn't receive success response from transport");
            }
        } catch (Exception e) {
            dropRpcObserve();
            throw e;
        }
    }

    // A transport restart loses the server side of the observation and Californium only re-registers it much later,
    // so drop it on any failure, and on every check with rpc_reobserve_each_check, for servers that lose it after
    // one RPC. Reactive, so nothing is sent to a possibly dead server; the transport keeps one RPC observation per
    // device, so the fresh one replaces this one.
    private void dropRpcObserve() {
        if (rpcObserveRelation != null) {
            rpcObserveRelation.reactiveCancel();
            rpcObserveRelation = null;
        }
    }

    @VisibleForTesting
    @Override
    protected void doRpcCheck() throws Exception {
        boolean ok = false;
        try {
            super.doRpcCheck();
            ok = true;
        } finally {
            if (!ok || config.isRpcReobserveEachCheck()) {
                dropRpcObserve();
            }
        }
    }

    @Override
    protected void destroyClient() throws Exception {
        if (rpcObserveRelation != null) {
            rpcObserveRelation.proactiveCancel();
            rpcObserveRelation = null;
        }
        if (rpcCoapClient != null) {
            rpcCoapClient.shutdown();
            rpcCoapClient = null;
        }
        if (coapClient != null) {
            coapClient.shutdown();
            coapClient = null;
            log.info("Disconnected CoAP client");
        }
    }

    @Override
    protected TransportType getTransportType() {
        return TransportType.COAP;
    }

}
