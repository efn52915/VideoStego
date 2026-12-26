package com.example.videostego

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleTrackTest {
    @Test
    fun parsesSrtAndFindsActiveCue() {
        val track = SubtitleTrack.parse(
            """1
00:00:01,000 --> 00:00:02,500
Hello world

2
00:00:03,000 --> 00:00:04,000
Second line
"""
        )
        requireNotNull(track)
        assertNull(track.textAt(500))
        assertEquals("Hello world", track.textAt(1_400))
        assertEquals("Second line", track.textAt(3_500))
        assertNull(track.textAt(5_000))
    }

    @Test
    fun parsesWebVttAndStripsBasicMarkup() {
        val track = SubtitleTrack.parse(
            """WEBVTT

00:00:00.500 --> 00:00:02.000
<b>Welcome</b> to the video
"""
        )
        requireNotNull(track)
        assertEquals("Welcome to the video", track.textAt(750))
    }
}
