#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JAR="$ROOT/app/libs/zip4j-2.11.5.jar"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
javac -source 8 -target 8 -cp "$JAR" -d "$TMP/classes" \
  "$ROOT/tools/zip4j-aes-patch/net/lingala/zip4j/crypto/AESEncrypter.java" \
  "$ROOT/tools/zip4j-aes-patch/net/lingala/zip4j/crypto/AESDecrypter.java"
cp "$JAR" "$TMP/zip4j-patched.jar"
jar uf "$TMP/zip4j-patched.jar" \
  -C "$TMP/classes" net/lingala/zip4j/crypto/AESEncrypter.class \
  -C "$TMP/classes" net/lingala/zip4j/crypto/AESDecrypter.class
cp "$TMP/zip4j-patched.jar" "$JAR"
echo "Patched provider-backed Zip4j AES encrypter/decrypter installed: $JAR"
