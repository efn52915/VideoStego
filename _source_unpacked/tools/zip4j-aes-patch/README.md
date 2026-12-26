# Zip4j WinZip AES provider patch

This source patch targets the project's bundled `app/libs/zip4j-2.11.5.jar`.

- `AESEncrypter.java`: existing provider-backed batched WinZip AES-CTR encryption.
- `AESDecrypter.java`: provider-backed batched WinZip AES-CTR decryption. It preserves PBKDF2, the little-endian WinZip nonce, AES-ECB counter keystream, HMAC-SHA1, and Zip4j's full-MAC return contract.
- `rebuild.sh`: compiles both classes for Java 8 and replaces those two class entries in the bundled jar.

Run from any working directory:

```sh
./tools/zip4j-aes-patch/rebuild.sh
```

The patch must be regression-tested with AES-128 and AES-256 archives, wrong passwords, corrupted ciphertext/MAC, and stock Zip4j interoperability before changing the bundled jar in another project.
