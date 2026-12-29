package com.dialbird.app.player

import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.os.Build
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies API-level gating for Bluetooth LE and high-depth PCM constants on real Android runtimes. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class AudioCapabilitiesDeviceTest {
    @Test
    fun apiGatedBluetoothAndPcmConstantsMatchDeviceSdk() {
        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_HEARING_AID))
        assertFalse(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_HDMI))

        assertTrue(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_PCM_16BIT))
        assertTrue(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_PCM_FLOAT))
        assertFalse(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_E_AC3))

        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_HEADSET))
            assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_SPEAKER))
            assertTrue(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_PCM_24BIT_PACKED))
            assertTrue(DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(AudioFormat.ENCODING_PCM_32BIT))
        } else {
            assertEquals(false, DialbirdAudioCapabilities.isBluetoothAudioDeviceType(26))
            assertEquals(false, DialbirdAudioCapabilities.isBluetoothAudioDeviceType(27))
            assertEquals(false, DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(21))
            assertEquals(false, DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(22))
        }

        if (Build.VERSION.SDK_INT >= 33) {
            assertTrue(DialbirdAudioCapabilities.isBluetoothAudioDeviceType(AudioDeviceInfo.TYPE_BLE_BROADCAST))
        } else {
            assertEquals(false, DialbirdAudioCapabilities.isBluetoothAudioDeviceType(30))
        }
    }
}
