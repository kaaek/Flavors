package com.flavors.contracts;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * Deterministic message ids (money-flow design section 3.1). A command's id is a name-based UUID (version 5) of
 * {@code "{campaignId}:{type}:{campaignVersion}"}, so writing the same command twice (a retried request, a replayed
 * review) produces the same outbox row, and a consumer's inbox sees the same id twice.
 */
public final class MessageIds {

    /** Fixed namespace of every Flavors name-based id. */
    public static final UUID NAMESPACE = UUID.fromString("6f1a4d2e-9c3b-5a7e-8d10-4b2c7e9a1f35");

    private MessageIds() {
    }

    /** RFC 4122 version 5 (SHA-1) UUID of {@code name} in {@link #NAMESPACE}. */
    public static UUID uuidV5(String name) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(toBytes(NAMESPACE));
            sha1.update(name.getBytes(StandardCharsets.UTF_8));
            byte[] hash = sha1.digest();
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            long msb = 0;
            long lsb = 0;
            for (int i = 0; i < 8; i++) {
                msb = (msb << 8) | (hash[i] & 0xff);
            }
            for (int i = 8; i < 16; i++) {
                lsb = (lsb << 8) | (hash[i] & 0xff);
            }
            return new UUID(msb, lsb);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is required by the JDK", e);
        }
    }

    /** The id of a command about one campaign at one campaign version. */
    public static UUID commandId(long campaignId, String type, long campaignVersion) {
        return uuidV5(campaignId + ":" + type + ":" + campaignVersion);
    }

    private static byte[] toBytes(UUID id) {
        byte[] bytes = new byte[16];
        long msb = id.getMostSignificantBits();
        long lsb = id.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            bytes[i] = (byte) (msb >>> (8 * (7 - i)));
            bytes[8 + i] = (byte) (lsb >>> (8 * (7 - i)));
        }
        return bytes;
    }
}
