# ZIP AES-256 provider-backed batch encryption patch

## Change
The bundled `app/libs/zip4j-2.11.5.jar` replaces Zip4j's pure-Java table AES engine in `AESEncrypter` with a provider-backed AES/ECB/NoPadding batch operation used as the WinZip AES-CTR keystream generator. Ciphertext is still authenticated with HMAC-SHA1, and the original Zip4j PBKDF2-HMAC-SHA1 key derivation, salt, password verifier, counter byte order, AES-256 key length, and 10-byte authentication code are retained.

The patch source is `tools/zip4j-aes-patch/net/lingala/zip4j/crypto/AESEncrypter.java`. Rebuild by compiling it against the unmodified Zip4j 2.11.5 jar and replacing the same class entry in the jar. Do not add the Java source as a normal app source because it intentionally replaces a class already inside the bundled dependency.

## Verification performed
- Kotlin Zip4j creator harness: AES-256 STORE round trip passed.
- Compatibility check: archive written with the patched encrypter was opened and fully decrypted by the **unmodified** Zip4j 2.11.5 AES decrypter; 96 MiB payload length and SHA-256 verified.

## Security and performance notes
This does not reduce AES key strength or remove HMAC authentication. The JCA provider is selected by Android at runtime; hardware acceleration is provider/device-dependent and is not guaranteed. The 96 MiB interoperability test is not a vivo-device performance benchmark. Benchmark the same large source on the target device before claiming a speedup.
