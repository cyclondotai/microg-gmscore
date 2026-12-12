/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast;

import org.microg.gms.cast.protocol.CastClientCertificate;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * TLS as a receiver does it, with a certificate that it signed itself. What makes one is not visible to Kotlin in other modules.
 */
final class LabTls {
    private LabTls() {
    }

    static SSLContext newServerContext() throws GeneralSecurityException {
        CastClientCertificate.Identity identity = CastClientCertificate.INSTANCE.generate(System.currentTimeMillis(), "receiver", null);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{new ServerKeyManager(identity)}, null, null);
        return context;
    }

    private static class ServerKeyManager extends X509ExtendedKeyManager {
        private static final String ALIAS = "receiver";

        private final CastClientCertificate.Identity identity;

        ServerKeyManager(CastClientCertificate.Identity identity) {
            this.identity = identity;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return new String[]{ALIAS};
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return new X509Certificate[]{identity.getCertificate()};
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return identity.getPrivateKey();
        }
    }
}
