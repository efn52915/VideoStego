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
 * Keeps unused keystream bytes between calls, as required by CTR when
 * compression emits chunks whose lengths are not multiples of 16 bytes.
 */
public class AESEncrypter implements Encrypter {
    private final SecureRandom random = new SecureRandom();
    private final byte[] saltBytes;
    private final byte[] derivedPasswordVerifier;
    private final Cipher aesEcb;
    private final Mac mac;
    private long nonce = 1L;
    private final byte[] pendingKeystream = new byte[16];
    private int pendingOffset = 16;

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
        if (buffer == null || offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new ZipException("Invalid AES input range");
        }
        if (length == 0) return 0;
        int position = offset;
        int end = offset + length;

        if (pendingOffset < 16) {
            int count = Math.min(end - position, 16 - pendingOffset);
            for (int i = 0; i < count; i++) buffer[position + i] ^= pendingKeystream[pendingOffset + i];
            position += count;
            pendingOffset += count;
        }

        int fullBlocks = (end - position) / 16;
        if (fullBlocks > 0) {
            byte[] counters = createCounters(nonce, fullBlocks);
            byte[] keyStream = null;
            try {
                keyStream = aesEcb.doFinal(counters);
                int bytes = fullBlocks * 16;
                for (int i = 0; i < bytes; i++) buffer[position + i] ^= keyStream[i];
                position += bytes;
                nonce += fullBlocks;
            } catch (Exception e) {
                throw new ZipException("WinZip AES bulk encryption failed", e);
            } finally {
                Arrays.fill(counters, (byte) 0);
                if (keyStream != null) Arrays.fill(keyStream, (byte) 0);
            }
        }

        int remaining = end - position;
        if (remaining > 0) {
            if (nonce > 0xffffffffL) throw new ZipException("WinZip AES counter exhausted");
            byte[] counter = createCounters(nonce++, 1);
            try {
                byte[] keyStream = aesEcb.doFinal(counter);
                for (int i = 0; i < remaining; i++) buffer[position + i] ^= keyStream[i];
                System.arraycopy(keyStream, 0, pendingKeystream, 0, 16);
                pendingOffset = remaining;
                Arrays.fill(keyStream, (byte) 0);
            } catch (Exception e) {
                throw new ZipException("WinZip AES partial-block encryption failed", e);
            } finally {
                Arrays.fill(counter, (byte) 0);
            }
        }

        // WinZip AES authenticates ciphertext, after CTR has transformed the bytes.
        mac.update(buffer, offset, length);
        return length;
    }

    private static byte[] createCounters(long firstNonce, int blocks) throws ZipException {
        if (firstNonce <= 0L || firstNonce + blocks - 1L > 0xffffffffL) {
            throw new ZipException("WinZip AES counter exhausted");
        }
        byte[] counters = new byte[blocks << 4];
        for (int block = 0; block < blocks; block++) {
            long counter = firstNonce + block;
            int p = block << 4;
            counters[p] = (byte) counter;
            counters[p + 1] = (byte) (counter >>> 8);
            counters[p + 2] = (byte) (counter >>> 16);
            counters[p + 3] = (byte) (counter >>> 24);
        }
        return counters;
    }

    public byte[] getFinalMac() {
        byte[] fullMac = mac.doFinal();
        return Arrays.copyOf(fullMac, 10); // WinZip AES stores only the first 10 HMAC-SHA1 bytes.
    }
    public byte[] getDerivedPasswordVerifier() { return derivedPasswordVerifier.clone(); }
    public byte[] getSaltBytes() { return saltBytes.clone(); }
}