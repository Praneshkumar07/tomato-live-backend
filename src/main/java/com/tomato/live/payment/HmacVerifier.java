package com.tomato.live.payment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Component
public class HmacVerifier {

    private static final long MAX_TOLERANCE_SECONDS = 300; // 5-minute replay window
    private final byte[] secretBytes;

    public HmacVerifier(@Value("${tomato.payment.webhook-secret}") String secret) {
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
    }

    public boolean verify(String signatureHeader, String rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank() || rawBody == null) {
            return false;
        }

        String timestampStr = null;
        String providedSig = null;

        // Parse "t=<unix seconds>,v1=<hex>"
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2);
            } else if (trimmed.startsWith("v1=")) {
                providedSig = trimmed.substring(3);
            }
        }

        if (timestampStr == null || providedSig == null) {
            return false;
        }

        // Reject replayed old timestamps
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException e) {
            return false;
        }
        if (Math.abs(Instant.now().getEpochSecond() - timestamp) > MAX_TOLERANCE_SECONDS) {
            return false;
        }

        String signedPayload = timestampStr + "." + rawBody;
        String expectedSig = computeHmacSha256Hex(signedPayload);

        // Constant-time comparison prevents timing attacks
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                providedSig.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    public String computeHmacSha256Hex(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}
