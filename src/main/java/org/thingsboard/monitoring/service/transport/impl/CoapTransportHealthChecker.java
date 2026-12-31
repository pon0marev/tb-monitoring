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
import org.eclipse.californium.core.config.CoapConfig;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.core.network.Endpoint;
import org.eclipse.californium.elements.config.Configuration;
import org.eclipse.californium.elements.config.SystemConfig;
import org.eclipse.californium.scandium.DTLSConnector;
import org.eclipse.californium.scandium.config.DtlsConfig;
import org.eclipse.californium.scandium.config.DtlsConnectorConfig;
import org.eclipse.californium.scandium.dtls.cipher.CipherSuite.CertificateKeyAlgorithm;
import org.eclipse.californium.scandium.dtls.x509.StaticNewAdvancedCertificateVerifier;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.config.transport.CoapTransportMonitoringConfig;
import org.thingsboard.monitoring.config.transport.TransportMonitoringTarget;
import org.thingsboard.monitoring.config.transport.TransportType;
import org.thingsboard.monitoring.service.transport.TransportHealthChecker;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
@Slf4j
public class CoapTransportHealthChecker extends TransportHealthChecker<CoapTransportMonitoringConfig> {

    static {
        SystemConfig.register();
        CoapConfig.register();
        DtlsConfig.register();
        // otherwise the first plain coap:// request writes Californium3.properties to the working dir (WARN if read-only)
        Configuration.createStandardWithoutFile();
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
            CoapClient client = new CoapClient(uri);
            if (CoAP.COAP_SECURE_URI_SCHEME.equalsIgnoreCase(URI.create(uri).getScheme())) {
                client.setEndpoint(createDtlsEndpoint());
            }
            client.setTimeout((long) config.getRequestTimeoutMs());
            coapClient = client;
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
            // CoapClient otherwise pins every request to the address of the first response, never re-resolving DNS
            coapClient.setDestinationContext(null);
            CoapResponse response = coapClient.post(payload, MediaTypeRegistry.APPLICATION_JSON);
            if (response == null) {
                // start over next time - a DTLS session the server lost (restart, NAT rebinding) never recovers on its own
                destroyClient();
                throw new IOException("No CoAP response within " + config.getRequestTimeoutMs() + " ms");
            }
            CoAP.ResponseCode code = response.getCode();
            if (code.codeClass != CoAP.CodeClass.SUCCESS_RESPONSE.value) {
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
            // only set for coaps - the plain coap one is Californium's shared default endpoint
            if (coapClient.getEndpoint() != null) {
                coapClient.getEndpoint().destroy();
            }
            coapClient = null;
            log.info("Disconnected CoAP client");
        }
    }

    @Override
    protected TransportType getTransportType() {
        return TransportType.COAP;
    }

    // server cert is checked the same way as by the HTTPS/MQTTS checks - against the JVM default truststore
    // (-Djavax.net.ssl.trustStore to override), including the hostname
    private static Endpoint createDtlsEndpoint() throws GeneralSecurityException {
        Configuration configuration = new Configuration();
        configuration.set(DtlsConfig.DTLS_ROLE, DtlsConfig.DtlsRole.CLIENT_ONLY);
        configuration.setAsList(DtlsConfig.DTLS_CERTIFICATE_KEY_ALGORITHMS, CertificateKeyAlgorithm.EC, CertificateKeyAlgorithm.RSA);
        // Californium offers only SHA256 by default, and the server aborts the handshake if any cert in its chain
        // is signed otherwise (e.g. Let's Encrypt ECDSA chains are SHA384withECDSA)
        configuration.setAsListFromText(DtlsConfig.DTLS_SIGNATURE_AND_HASH_ALGORITHMS,
                "SHA256withECDSA", "SHA384withECDSA", "SHA512withECDSA", "SHA256withRSA", "SHA384withRSA", "SHA512withRSA");
        // curves of all trusted keys get enabled, and the JVM truststore may hold P-521 roots, which Californium rejects by default
        configuration.set(DtlsConfig.DTLS_RECOMMENDED_CURVES_ONLY, false);
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init((KeyStore) null);
        X509Certificate[] trustedCertificates = ((X509TrustManager) trustManagerFactory.getTrustManagers()[0]).getAcceptedIssuers();
        // Scandium treats an empty list as trust-all
        if (trustedCertificates.length == 0) {
            throw new GeneralSecurityException("JVM truststore has no trusted certificates");
        }
        DtlsConnectorConfig dtlsConfig = DtlsConnectorConfig.builder(configuration)
                .setAdvancedCertificateVerifier(StaticNewAdvancedCertificateVerifier.builder()
                        .setTrustedCertificates(trustedCertificates)
                        .build())
                .build();
        return new CoapEndpoint.Builder()
                .setConfiguration(configuration)
                .setConnector(new DTLSConnector(dtlsConfig))
                .build();
    }

}
