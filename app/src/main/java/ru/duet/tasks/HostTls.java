package ru.duet.tasks;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Calendar;
import java.util.Locale;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509KeyManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

final class HostTls {
    private static final String ALIAS = "duet-phone-host";
    record Identity(SSLContext context, String pin) {}

    static synchronized Identity server() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            Calendar expiry = Calendar.getInstance();
            expiry.add(Calendar.YEAR, 20);
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                    .setCertificateSubject(new X500Principal("CN=Duet Phone Host"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotAfter(expiry.getTime())
                    .build());
            generator.generateKeyPair();
        }
        X509Certificate certificate = (X509Certificate) store.getCertificate(ALIAS);
        PrivateKey key = (PrivateKey) store.getKey(ALIAS, null);
        X509KeyManager manager = new X509KeyManager() {
            @Override public String[] getClientAliases(String type, Principal[] issuers) { return null; }
            @Override public String chooseClientAlias(String[] types, Principal[] issuers, java.net.Socket socket) { return null; }
            @Override public String[] getServerAliases(String type, Principal[] issuers) {
                return type.equals("RSA") ? new String[]{ALIAS} : null;
            }
            @Override public String chooseServerAlias(String type, Principal[] issuers, java.net.Socket socket) {
                return type.equals("RSA") ? ALIAS : null;
            }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return ALIAS.equals(alias) ? new X509Certificate[]{certificate} : null;
            }
            @Override public PrivateKey getPrivateKey(String alias) { return ALIAS.equals(alias) ? key : null; }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(new KeyManager[]{manager}, null, null);
        return new Identity(tls, fingerprint(certificate));
    }

    static SSLContext client(String pin) throws Exception {
        X509TrustManager verifier = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client authentication is unavailable");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0 || !matches(chain[0], pin)) {
                        throw new CertificateException("Duet host certificate does not match the invitation");
                    }
                    chain[0].checkValidity();
                } catch (CertificateException error) {
                    throw error;
                } catch (Exception error) {
                    throw new CertificateException(error);
                }
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{verifier}, null);
        return tls;
    }

    static boolean matchesPeer(SSLSession session, String pin) {
        try {
            return matches((X509Certificate) session.getPeerCertificates()[0], pin);
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean matches(X509Certificate certificate, String pin) throws Exception {
        return MessageDigest.isEqual(fingerprint(certificate).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                pin.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static String fingerprint(X509Certificate certificate) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest) text.append(String.format(Locale.ROOT, "%02x", value & 0xFF));
        return text.toString();
    }
}
