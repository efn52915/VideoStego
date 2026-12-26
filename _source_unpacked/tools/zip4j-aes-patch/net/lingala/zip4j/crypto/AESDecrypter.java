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
 *
 * Zip4j 2.11.5's stock AESDecrypter invokes its pure-Java AES engine once per
 * 16-byte counter block. This implementation submits a whole read buffer of
 * counter blocks to the platform AES provider in one call. The WinZip AES wire
 * format is unchanged: PBKDF2 key derivation, little-endian 32-bit nonce,
 * AES-ECB-generated CTR keystream, ciphertext HMAC-SHA1, and the 10-byte MAC.
 */
public class AESDecrypter implements Decrypter {
    private final Cipher aesEcb;
    private final Mac mac;
    private int nonce = 1;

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
        int blocks = (length + 15) >>> 4;
        if (nonce <= 0 || (long) nonce + blocks - 1L > 0xffffffffL) {
            throw new ZipException("WinZip AES counter exhausted");
        }

        byte[] counters = new byte[blocks << 4];
        byte[] keyStream = null;
        for (int block = 0, counter = nonce; block < blocks; block++, counter++) {
            int p = block << 4;
            counters[p] = (byte) counter;
            counters[p + 1] = (byte) (counter >>> 8);
            counters[p + 2] = (byte) (counter >>> 16);
            counters[p + 3] = (byte) (counter >>> 24);
        }

        try {
            // WinZip AES authenticates ciphertext, so update HMAC before XOR decryption.
            mac.update(buffer, offset, length);
            keyStream = aesEcb.doFinal(counters);
            for (int i = 0; i < length; i++) {
                buffer[offset + i] ^= keyStream[i];
            }
            nonce += blocks;
            return length;
        } catch (Exception e) {
            throw new ZipException("WinZip AES bulk decryption failed", e);
        } finally {
            Arrays.fill(counters, (byte) 0);
            if (keyStream != null) Arrays.fill(keyStream, (byte) 0);
        }
    }

    public byte[] getCalculatedAuthenticationBytes(int length) {
        // Zip4j's caller always copies the first 10 bytes from this full HMAC-SHA1
        // result; the argument controls the legacy MacBasedPRF finalization path,
        // not the returned array length. Preserve that contract exactly.
        return mac.doFinal();
    }
}
