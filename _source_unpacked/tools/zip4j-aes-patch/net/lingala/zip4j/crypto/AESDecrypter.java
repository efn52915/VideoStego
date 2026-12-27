package net.lingala.zip4j.crypto;

import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.AESExtraDataRecord;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.exception.ZipException.Type;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.Arrays;

/**
 * Provider-backed, batched WinZip AES-CTR decrypter for Zip4j 2.11.5.
 * Retains unused CTR keystream bytes across arbitrary input chunk boundaries.
 */
public class AESDecrypter implements Decrypter {
    private final Cipher aesEcb;
    private final Mac mac;
    private long nonce = 1L;
    private final byte[] pendingKeystream = new byte[16];
    private int pendingOffset = 16;
    // Keep read-ahead ciphertext buffered so Zip4j can exclude pushed-back bytes.
    private static final int MAC_BUFFER_SIZE = 4096;
    private final byte[] macBuffer = new byte[MAC_BUFFER_SIZE];
    private int macBufferLength = 0;

    public AESDecrypter(AESExtraDataRecord aesExtraDataRecord, char[] password,
                        byte[] salt, byte[] passwordVerifier,
                        boolean useUtf8ForPassword) throws ZipException {
        if (password == null || password.length == 0) {
            throw new ZipException("empty or null password provided for AES decryption", Type.WRONG_PASSWORD);
        }
        if (aesExtraDataRecord == null || salt == null || passwordVerifier == null) {
            throw new ZipException("Invalid AES decryption parameters");
        }
        AesKeyStrength strength = aesExtraDataRecord.getAesKeyStrength();
        if (strength != AesKeyStrength.KEY_STRENGTH_128 && strength != AesKeyStrength.KEY_STRENGTH_256) {
            throw new ZipException("Invalid AES key strength");
        }

        byte[] derived = AesCipherUtil.derivePasswordBasedKey(salt, password, strength, useUtf8ForPassword);
        int keyLength = strength.getKeyLength();
        int macLength = strength.getMacLength();
        byte[] expectedVerifier = Arrays.copyOfRange(derived, keyLength + macLength,
                keyLength + macLength + 2);
        try {
            if (!Arrays.equals(passwordVerifier, expectedVerifier)) {
                throw new ZipException("Wrong Password", Type.WRONG_PASSWORD);
            }
            aesEcb = Cipher.getInstance("AES/ECB/NoPadding");
            aesEcb.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(derived, 0, keyLength, "AES"));
            mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(derived, keyLength, macLength, "HmacSHA1"));
        } catch (ZipException e) {
            throw e;
        } catch (Exception e) {
            throw new ZipException("Unable to initialize provider-backed WinZip AES decryption", e);
        } finally {
            Arrays.fill(derived, (byte) 0);
            Arrays.fill(expectedVerifier, (byte) 0);
        }
    }

    @Override
    public int decryptData(byte[] buffer, int offset, int length) throws ZipException {
        if (buffer == null || offset < 0 || length < 0 || offset > buffer.length - length) {
            throw new ZipException("Invalid AES input range");
        }
        if (length == 0) return 0;

        // Authenticate the original ciphertext before decrypting it in place.
        updateMac(buffer, offset, length);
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
                throw new ZipException("WinZip AES bulk decryption failed", e);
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
                throw new ZipException("WinZip AES partial-block decryption failed", e);
            } finally {
                Arrays.fill(counter, (byte) 0);
            }
        }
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

    public byte[] getCalculatedAuthenticationBytes(int numberOfBytesPushedBack) {
        if (numberOfBytesPushedBack < 0 || numberOfBytesPushedBack > macBufferLength) {
            throw new IllegalArgumentException("Invalid number of bytes pushed back for AES MAC");
        }
        int bytesToAuthenticate = macBufferLength - numberOfBytesPushedBack;
        if (bytesToAuthenticate > 0) {
            mac.update(macBuffer, 0, bytesToAuthenticate);
        }
        Arrays.fill(macBuffer, (byte) 0);
        macBufferLength = 0;
        return mac.doFinal();
    }

    private void updateMac(byte[] buffer, int offset, int length) {
        if (macBufferLength + length > MAC_BUFFER_SIZE) {
            mac.update(macBuffer, 0, macBufferLength);
            Arrays.fill(macBuffer, (byte) 0);
            macBufferLength = 0;
        }
        if (length > MAC_BUFFER_SIZE) {
            int directLength = length - MAC_BUFFER_SIZE;
            mac.update(buffer, offset, directLength);
            offset += directLength;
            length = MAC_BUFFER_SIZE;
        }
        System.arraycopy(buffer, offset, macBuffer, macBufferLength, length);
        macBufferLength += length;
    }
}