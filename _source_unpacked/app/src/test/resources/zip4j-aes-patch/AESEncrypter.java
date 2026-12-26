package net.lingala.zip4j.crypto;

import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Provider-backed, batched WinZip AES-CTR encrypter for Zip4j 2.11.5.
 * Preserves the WinZip AES salt/verifier/CTR/HMAC-SHA1 wire format.
 */
public class AESEncrypter implements Encrypter {
    private final SecureRandom random = new SecureRandom();
    private final byte[] saltBytes;
    private final byte[] derivedPasswordVerifier;
    private final Cipher aesEcb;
    private final Mac mac;
    private int nonce = 1;
    private boolean finished;

    public AESEncrypter(char[] password, AesKeyStrength strength, boolean useUtf8ForPassword) throws ZipException {
        if (password == null || password.length == 0) throw new ZipException("input password is empty or null");
        if (strength != AesKeyStrength.KEY_STRENGTH_128 && strength != AesKeyStrength.KEY_STRENGTH_256) {
            throw new ZipException("Invalid AES key strength");
        }
        int saltLength = strength.getSaltLength();
        saltBytes = new byte[saltLength];
        random.nextBytes(saltBytes);
        byte[] derived = AesCipherUtil.derivePasswordBasedKey(saltBytes, password, strength, useUtf8ForPassword);
        int keyLength = strength.getKeyLength();
        int macLength = strength.getMacLength();
        derivedPasswordVerifier = Arrays.copyOfRange(derived, keyLength + macLength, keyLength + macLength + 2);
        try {
            aesEcb = Cipher.getInstance("AES/ECB/NoPadding");
            aesEcb.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(derived, 0, keyLength, "AES"));
            mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(derived, keyLength, macLength, "HmacSHA1"));
        } catch (Exception e) {
            throw new ZipException("Unable to initialize provider-backed WinZip AES", e);
        } finally {
            Arrays.fill(derived, (byte) 0);
        }
    }

    @Override public int encryptData(byte[] buffer) throws ZipException {
        return encryptData(buffer, 0, buffer.length);
    }

    @Override public int encryptData(byte[] buffer, int offset, int length) throws ZipException {
        if (finished) throw new ZipException("AES Encrypter is in finished state");
        if (buffer == null || offset < 0 || length < 0 || offset + length > buffer.length) throw new ZipException("Invalid AES input range");
        if (length == 0) return 0;
        if ((length & 15) != 0) finished = true;
        int blocks = (length + 15) >>> 4;
        if (nonce <= 0 || (long) nonce + blocks - 1L > 0xffffffffL) throw new ZipException("WinZip AES counter exhausted");
        byte[] counters = new byte[blocks << 4];
        for (int block = 0, counter = nonce; block < blocks; block++, counter++) {
            int p = block << 4;
            counters[p] = (byte) counter;
            counters[p + 1] = (byte) (counter >>> 8);
            counters[p + 2] = (byte) (counter >>> 16);
            counters[p + 3] = (byte) (counter >>> 24);
        }
        try {
            byte[] keyStream = aesEcb.doFinal(counters);
            for (int i = 0; i < length; i++) buffer[offset + i] ^= keyStream[i];
            mac.update(buffer, offset, length);
            Arrays.fill(keyStream, (byte) 0);
            nonce += blocks;
            return length;
        } catch (Exception e) {
            throw new ZipException("WinZip AES bulk encryption failed", e);
        } finally {
            Arrays.fill(counters, (byte) 0);
        }
    }

    public byte[] getFinalMac() { return mac.doFinal(); }
    public byte[] getDerivedPasswordVerifier() { return derivedPasswordVerifier.clone(); }
    public byte[] getSaltBytes() { return saltBytes.clone(); }
}
