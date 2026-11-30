package com.flavors.service.impl;

import com.flavors.platform.web.ProblemException;
import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class ClaimPhonePrivacy {
    private static final PhoneNumberUtil PHONE = PhoneNumberUtil.getInstance();
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The stored value is the 12-byte GCM nonce followed by the ciphertext and its tag (V4). */
    private static final int NONCE_LENGTH = 12;
    /** How many of the last digits the brand sees. */
    private static final int VISIBLE_DIGITS = 2;
    /** What the brand sees when the number cannot be read: nothing of it. */
    static final String HIDDEN_PHONE = "********";
    private final SecretKeySpec encryption;
    private final SecretKeySpec lookup;

    ClaimPhonePrivacy(@Value("${flavors.claim.encryption-key}") String encryption,
                      @Value("${flavors.claim.lookup-key}") String lookup) {
        this.encryption = key(encryption, "AES", "FLAVORS_CLAIM_ENCRYPTION_KEY");
        this.lookup = key(lookup, "HmacSHA256", "FLAVORS_CLAIM_LOOKUP_KEY");
        if (this.encryption != null && this.lookup != null
                && MessageDigest.isEqual(this.encryption.getEncoded(), this.lookup.getEncoded())) {
            throw new IllegalArgumentException("The claim encryption and lookup keys must be different.");
        }
    }

    static String normalize(String input) {
        if (input == null || input.length() > 40 || !input.strip().matches("\\+?[0-9][0-9 ().-]*")) {
            throw invalidPhone();
        }
        try {
            var number = PHONE.parse(input.strip(), "LB");
            if (PHONE.isValidNumber(number)) {
                return PHONE.format(number, PhoneNumberUtil.PhoneNumberFormat.E164);
            }
        } catch (NumberParseException e) {
            throw invalidPhone();
        }
        throw invalidPhone();
    }

    String hash(long offerId, String phone) {
        if (lookup == null || encryption == null) {
            throw new ProblemException(HttpStatus.SERVICE_UNAVAILABLE, "Offer claiming is temporarily unavailable.");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(lookup);
            // Scope equality to one offer so the lookup key does not correlate diners across campaigns.
            mac.update(ByteBuffer.allocate(Long.BYTES).putLong(offerId).array());
            return HexFormat.of().formatHex(mac.doFinal(phone.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not protect the phone number.", e);
        }
    }

    byte[] encrypt(String phone) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryption, new GCMParameterSpec(128, nonce));
            byte[] ciphertext = cipher.doFinal(phone.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not protect the phone number.", e);
        }
    }

    /**
     * The diner's number as the brand may see it (NF-14): the country code and the last two digits, every other digit
     * hidden, e.g. {@code +961 *****56}. The full number is decrypted only inside this method and never leaves it.
     * A number that cannot be read (no key configured, or a damaged value) is hidden completely.
     */
    String masked(byte[] phoneEnc) {
        String phone = decrypt(phoneEnc);
        if (phone == null) {
            return HIDDEN_PHONE;
        }
        try {
            // Stored numbers are E.164 (see normalize), so no default region is needed.
            var number = PHONE.parse(phone, null);
            String digits = PHONE.getNationalSignificantNumber(number);
            if (digits.length() <= VISIBLE_DIGITS) {
                return HIDDEN_PHONE;
            }
            return "+" + number.getCountryCode() + " " + "*".repeat(digits.length() - VISIBLE_DIGITS)
                    + digits.substring(digits.length() - VISIBLE_DIGITS);
        } catch (NumberParseException e) {
            return HIDDEN_PHONE;
        }
    }

    private String decrypt(byte[] phoneEnc) {
        if (encryption == null || phoneEnc == null || phoneEnc.length <= NONCE_LENGTH) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryption, new GCMParameterSpec(128, phoneEnc, 0, NONCE_LENGTH));
            return new String(cipher.doFinal(phoneEnc, NONCE_LENGTH, phoneEnc.length - NONCE_LENGTH),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    static String newToken() {
        byte[] token = new byte[32];
        RANDOM.nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private static SecretKeySpec key(String value, String algorithm, String variable) {
        if (value.isBlank()) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(variable + " must contain 32 Base64-encoded bytes.");
        }
        if (bytes.length != 32) {
            throw new IllegalArgumentException(variable + " must contain 32 Base64-encoded bytes.");
        }
        return new SecretKeySpec(bytes, algorithm);
    }

    private static ProblemException invalidPhone() {
        return new ProblemException(HttpStatus.BAD_REQUEST, "Enter a valid phone number, including the country code if needed.");
    }
}
