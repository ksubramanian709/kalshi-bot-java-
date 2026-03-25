package com.kalshi.bot;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

public class KalshiAuth {

    private static final String WS_SIGN_PATH = "/trade-api/ws/v2";

    public static PrivateKey loadPrivateKeyPem(String path) throws IOException {
        try (PEMParser parser = new PEMParser(new FileReader(path))) {
            Object obj = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
            if (obj instanceof PrivateKeyInfo pki) {
                return converter.getPrivateKey(pki);
            }
            if (obj instanceof PEMKeyPair pkp) {
                return converter.getKeyPair(pkp).getPrivate();
            }
            throw new IOException("PEM must be PKCS#8 (BEGIN PRIVATE KEY) or RSA (BEGIN RSA PRIVATE KEY): " + path);
        }
    }

    public static String signPssSha256(PrivateKey privateKey, String message) {
        try {
            PSSParameterSpec pssSpec = new PSSParameterSpec(
                    "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1);
            Signature sig = Signature.getInstance("RSASSA-PSS");
            sig.setParameter(pssSpec);
            sig.initSign(privateKey);
            sig.update(message.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] signed = sig.sign();
            return Base64.getEncoder().encodeToString(signed);
        } catch (Exception e) {
            throw new RuntimeException("PSS-SHA256 signing failed", e);
        }
    }

    public static String websocketAuthFailureReason() {
        String keyId = KalshiClient.env("KALSHI_API_KEY_ID");
        String keyPath = KalshiClient.env("KALSHI_PRIVATE_KEY_PATH");
        if (keyId == null || keyId.isEmpty() || keyPath == null || keyPath.isEmpty()) {
            return null;
        }
        String stripped = keyPath.strip();
        if (stripped.startsWith("-----BEGIN") || (stripped.length() > 200 ? stripped.substring(0, 200) : stripped).contains("PRIVATE KEY")) {
            return "KALSHI_PRIVATE_KEY_PATH must be a file path (e.g. $HOME/.config/kalshi/key.pem), "
                    + "not the key text.\nSave the key into that file, then export only the path.";
        }
        Path p = Path.of(keyPath).toAbsolutePath();
        if (keyPath.startsWith("~")) {
            p = Path.of(System.getProperty("user.home"), keyPath.substring(1));
        }
        if (!Files.isRegularFile(p)) {
            String display = keyPath.length() > 80 ? keyPath.substring(0, 80) + "…" : keyPath;
            return "Private key file not found: " + display
                    + "\nSet KALSHI_PRIVATE_KEY_PATH to the real .pem file path.";
        }
        return null;
    }

    public static Map<String, String> buildWebSocketHeaders() {
        String keyId = KalshiClient.env("KALSHI_API_KEY_ID");
        String keyPath = KalshiClient.env("KALSHI_PRIVATE_KEY_PATH");
        if (keyId == null || keyId.isEmpty() || keyPath == null || keyPath.isEmpty()) {
            return null;
        }
        Path p = Path.of(keyPath);
        if (keyPath.startsWith("~")) {
            p = Path.of(System.getProperty("user.home"), keyPath.substring(1));
        }
        if (!Files.isRegularFile(p)) return null;

        try {
            PrivateKey privateKey = loadPrivateKeyPem(p.toString());
            String timestampMs = String.valueOf(System.currentTimeMillis());
            String signPayload = timestampMs + "GET" + WS_SIGN_PATH;
            String signature = signPssSha256(privateKey, signPayload);

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("KALSHI-ACCESS-KEY", keyId);
            headers.put("KALSHI-ACCESS-SIGNATURE", signature);
            headers.put("KALSHI-ACCESS-TIMESTAMP", timestampMs);
            return headers;
        } catch (IOException e) {
            return null;
        }
    }
}
