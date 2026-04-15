/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.bluetooth.cts_root

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_PRIVILEGED
import android.Manifest.permission.BLUETOOTH_SCAN
import android.Manifest.permission.DUMP
import android.Manifest.permission.PACKAGE_USAGE_STATS
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.bluetooth.test_utils.BlockingBluetoothAdapter
import android.bluetooth.test_utils.TestUtil
import android.bluetooth.test_utils.TestUtil.hasBluetooth
import android.bluetooth.test_utils.TestUtil.isAutomotive
import android.bluetooth.test_utils.TestUtil.isBleSupported
import android.bluetooth.test_utils.TestUtil.isTv
import android.bluetooth.test_utils.TestUtil.isWatch
import android.content.pm.PackageManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import androidx.test.platform.app.InstrumentationRegistry
import com.android.compatibility.common.util.CddTest
import com.android.helpers.StatsdHelper
import com.android.os.nano.AtomsProto
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "BluetoothCddRootTest"

/** Test cases that can only run in rooted environments */
@RunWith(AndroidJUnit4::class)
@SmallTest
class BluetoothCddRootTest {

    private val adapter = BlockingBluetoothAdapter.adapter
    private val context = InstrumentationRegistry.getInstrumentation().context
    private var hasBluetooth = false

    @Before
    fun setUp() {
        hasBluetooth = context.hasBluetooth()
        Assume.assumeTrue(hasBluetooth)
        TestUtil.adoptPermissionAsShellUid(
            BLUETOOTH_CONNECT,
            BLUETOOTH_PRIVILEGED,
            BLUETOOTH_SCAN,
            DUMP,
            PACKAGE_USAGE_STATS,
        )
        assertThat(TestUtil.getAdoptedShellPermissions())
            .containsAtLeast(
                BLUETOOTH_CONNECT,
                BLUETOOTH_PRIVILEGED,
                BLUETOOTH_SCAN,
                DUMP,
                PACKAGE_USAGE_STATS,
            )
        if (adapter.isEnabled) {
            assertThat(BlockingBluetoothAdapter.disable(true)).isTrue()
            try {
                Thread.sleep(BLUETOOTH_TOGGLE_DELAY_MS.toLong())
            } catch (ignored: InterruptedException) {}
        }
    }

    @After
    fun tearDown() {
        if (!hasBluetooth) {
            return
        }
        if (adapter.state != BluetoothAdapter.STATE_OFF) {
            if (adapter.state == BluetoothAdapter.STATE_ON) {
                assertThat(BlockingBluetoothAdapter.disable(true)).isTrue()
            }
            try {
                Thread.sleep(BLUETOOTH_TOGGLE_DELAY_MS.toLong())
            } catch (ignored: InterruptedException) {}
        }
        TestUtil.dropPermissionAsShellUid()
    }

    @CddTest(requirements = ["7.4.3/C-1-1"])
    @Test
    fun test_C_1_1_VrHighPerformance() {
        Assume.assumeTrue(
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_VR_MODE_HIGH_PERFORMANCE)
        )
        assertThat(hasBluetooth).isTrue()
        val version = getBluetoothVersion()
        assertThat(version.hciVersion).isAtLeast(BLUETOOTH_CORE_SPECIFICATION_4_2)
        assertThat(context.isBleSupported()).isTrue()
        // TODO: Enforce LE data length extension
    }

    @CddTest(requirements = ["7.4.3/H-1-1"])
    @Test
    fun test_H_1_1_AshaRequirements() {
        Assume.assumeTrue(hasBluetooth)
        Assume.assumeTrue("Skip 7.4.3/H-1-1 test for non-BLE devices", context.isBleSupported())
        Assume.assumeFalse("Skip 7.4.3/H-1-1 test for automotive devices", context.isAutomotive())
        Assume.assumeFalse("Skip 7.4.3/H-1-1 test for watch devices", context.isWatch())
        Assume.assumeFalse("Skip 7.4.3/H-1-1 test for TV devices", context.isTv())
        val version = getBluetoothVersion()
        Assume.assumeTrue(version.hciVersion >= BLUETOOTH_CORE_SPECIFICATION_5_0)
        assertThat(BlockingBluetoothAdapter.enable()).isTrue()
        assertThat(adapter.supportedProfiles).contains(BluetoothProfile.HEARING_AID)
        val connector =
            TestUtil.BluetoothCtsServiceConnector(
                TAG,
                BluetoothProfile.HEARING_AID,
                adapter,
                context,
            )
        try {
            assertThat(connector.openProfileProxyAsync()).isTrue()
            assertThat(connector.waitForProfileConnect()).isTrue()
            assertThat(connector.profileProxy).isNotNull()
        } finally {
            connector.closeProfileProxy()
        }
    }

    @CddTest(requirements = ["7.4.3/C-12-1"])
    @Test
    fun test_C_12_1_Bluetooth5Requirements() {
        Assume.assumeTrue(hasBluetooth)
        val version = getBluetoothVersion()
        if (version.hciVersion >= BLUETOOTH_CORE_SPECIFICATION_5_0) {
            // Assert LMP Version is larger than or equal to HCI version
            assertThat(version.lmpVersion).isAtLeast(version.hciVersion)
            assertThat(adapter.isLe2MPhySupported).isTrue()
            assertThat(adapter.isLeCodedPhySupported).isTrue()
            assertThat(adapter.isLeExtendedAdvertisingSupported).isTrue()
            assertThat(adapter.isLePeriodicAdvertisingSupported).isTrue()
            assertThat(adapter.isMultipleAdvertisementSupported).isTrue()
            // TODO: Enforce number of advertisement supported
            // TODO: Enforce number of concurrent LE-ACL connections supported
        }
    }

    /**
     * Get Bluetooth version information. Bluetooth is enabled after this method call.
     *
     * Requires ROOT access on the running Android device
     *
     * @return Bluetooth version proto
     */
    private fun getBluetoothVersion(): AtomsProto.BluetoothLocalVersionsReported {
        val permissionsAdopted = TestUtil.getAdoptedShellPermissions()
        val permissionArray = permissionsAdopted.toTypedArray()
        if (adapter.isEnabled) {
            assertThat(BlockingBluetoothAdapter.disable(true)).isTrue()
            try {
                Thread.sleep(BLUETOOTH_TOGGLE_DELAY_MS.toLong())
            } catch (ignored: InterruptedException) {}
        }
        val statsdHelper = StatsdHelper()
        // Requires root to enable metrics
        assertThat(statsdHelper.addEventConfig(listOf(BLUETOOTH_LOCAL_VERSION_REPORTED_ATOM_ID)))
            .isTrue()
        assertThat(BlockingBluetoothAdapter.enable()).isTrue()
        val metrics = statsdHelper.eventMetrics
        val summaryAtom = AtomsProto.BluetoothLocalVersionsReported()
        // When multiple atoms are reported use the maximum value of HCI version
        // They should really all be the same
        for ((i, data) in metrics.withIndex()) {
            val atom = data.atom.bluetoothLocalVersionsReported ?: continue
            Log.i(TAG, "[$i] HCI version is ${atom.hciVersion}, LMP version is ${atom.lmpVersion}")
            assertThat(atom.lmpManufacturerName).isGreaterThan(0)
            assertThat(atom.lmpVersion).isGreaterThan(0)
            assertThat(atom.hciVersion).isGreaterThan(0)
            if (atom.hciVersion > summaryAtom.hciVersion) {
                summaryAtom.lmpManufacturerName = atom.lmpManufacturerName
                summaryAtom.lmpVersion = atom.lmpVersion
                summaryAtom.lmpSubversion = atom.lmpSubversion
                summaryAtom.hciVersion = atom.hciVersion
                summaryAtom.hciRevision = atom.hciRevision
            }
        }
        TestUtil.dropPermissionAsShellUid()
        TestUtil.adoptPermissionAsShellUid(*permissionArray)
        return summaryAtom
    }

    companion object {
        private const val BLUETOOTH_CORE_SPECIFICATION_4_2 = 0x08
        private const val BLUETOOTH_CORE_SPECIFICATION_5_0 = 0x09
        private const val BLUETOOTH_LOCAL_VERSION_REPORTED_ATOM_ID = 530

        // Some devices need some extra time after entering STATE_OFF
        private const val BLUETOOTH_TOGGLE_DELAY_MS = 2000
    }
}
