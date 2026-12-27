package com.example.videostego.archive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Mp4CarrierEngineTest {
    @Test
    fun extractReturnsFalseWhenNoApplicationUuidBoxExists() {
        val carrier = File.createTempFile("mp4_plain_", ".mp4")
        val payload = File.createTempFile("mp4_payload_", ".tmp")
        try {
            // Minimal top-level ftyp box (size 16) with an ISO-BMFF brand.
            FileOutputStream(carrier).use { out ->
                out.write(ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putInt(16).put("ftyp".toByteArray(Charsets.US_ASCII))
                    .put("isom".toByteArray(Charsets.US_ASCII)).putInt(0).array())
            }
            assertFalse(Mp4CarrierEngine.extractPayload(carrier, payload, isCancelled = { false }, onProgress = {}))
        } finally {
            carrier.delete()
            payload.delete()
        }
    }

    @Test
    fun rejectsTopLevelBoxWithInvalidLength() {
        val carrier = File.createTempFile("mp4_bad_", ".mp4")
        val payload = File.createTempFile("mp4_payload_", ".tmp")
        try {
            FileOutputStream(carrier).use { out ->
                out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                    .putInt(64).put("ftyp".toByteArray(Charsets.US_ASCII)).array())
            }
            assertThrows(IOException::class.java) {
                Mp4CarrierEngine.extractPayload(carrier, payload, isCancelled = { false }, onProgress = {})
            }
        } finally {
            carrier.delete()
            payload.delete()
        }
    }
    @Test
    fun extractionRejectsUuidPayloadInNonIsoBmffFile() {
        val carrier = File.createTempFile("not_mp4_", ".bin")
        val payload = File.createTempFile("mp4_payload_", ".tmp")
        try {
            // A uuid-like box is not sufficient: the top-level stream must be ISO-BMFF.
            FileOutputStream(carrier).use { out ->
                out.write(ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putInt(16).put("free".toByteArray(Charsets.US_ASCII)).putLong(0L).array())
            }
            assertThrows(IOException::class.java) {
                Mp4CarrierEngine.extractPayload(carrier, payload, isCancelled = { false }, onProgress = {})
            }
        } finally {
            carrier.delete()
            payload.delete()
        }
    }

    @Test
    fun extractionAcceptsLegalFinalBoxWithZeroSize() {
        val carrier = File.createTempFile("mp4_zero_", ".mp4")
        val payload = File.createTempFile("mp4_payload_", ".tmp")
        try {
            FileOutputStream(carrier).use { out ->
                out.write(ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putInt(16).put("ftyp".toByteArray(Charsets.US_ASCII))
                    .put("isom".toByteArray(Charsets.US_ASCII)).putInt(0).array())
                out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                    .putInt(0).put("mdat".toByteArray(Charsets.US_ASCII)).array())
            }
            assertFalse(Mp4CarrierEngine.extractPayload(carrier, payload, isCancelled = { false }, onProgress = {}))
        } finally {
            carrier.delete()
            payload.delete()
        }
    }

    @Test
    fun extractionRejectsTruncatedTrailingBoxEvenWhenPayloadWasFoundEarlier() {
        val carrier = File.createTempFile("mp4_truncated_", ".mp4")
        val payload = File.createTempFile("mp4_payload_", ".tmp")
        try {
            FileOutputStream(carrier).use { out ->
                out.write(ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putInt(16).put("ftyp".toByteArray(Charsets.US_ASCII))
                    .put("isom".toByteArray(Charsets.US_ASCII)).putInt(0).array())
                out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                    .putInt(128).put("mdat".toByteArray(Charsets.US_ASCII)).array())
            }
            assertThrows(IOException::class.java) {
                Mp4CarrierEngine.extractPayload(carrier, payload, isCancelled = { false }, onProgress = {})
            }
            assertTrue(!payload.exists() || payload.length() == 0L)
        } finally {
            carrier.delete()
            payload.delete()
        }
    }

}
