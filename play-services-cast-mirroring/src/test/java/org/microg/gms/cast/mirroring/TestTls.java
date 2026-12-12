/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring;

import org.microg.gms.cast.protocol.CastClientCertificate;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * TLS as a receiver does it, with a certificate that it signed itself. What makes one is not visible to Kotlin in other modules.
 */
final class TestTls {
    private TestTls() {
    }

    static SSLContext newServerContext() throws GeneralSecurityException, IOException {
        CastClientCertificate.Identity identity = CastClientCertificate.INSTANCE.generate(System.currentTimeMillis(), "receiver", null);
        char[] password = new char[0];
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null);
        keys.setKeyEntry("receiver", identity.getPrivateKey(), password, new Certificate[]{identity.getCertificate()});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }
}
