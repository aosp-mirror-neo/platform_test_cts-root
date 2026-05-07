/*
 * Copyright (C) 2025 The Android Open Source Project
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

package android.permission.cts_root

import android.Manifest
import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.content.pm.PackageManagerInternal
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.permission.flags.Flags
import android.platform.test.annotations.RequiresFlagsEnabled
import android.platform.test.flag.junit.DeviceFlagsValueProvider
import android.util.SparseIntArray
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.android.compatibility.common.util.SystemUtil
import com.android.server.LocalManagerRegistry
import com.android.server.LocalServices
import com.android.server.SystemConfig
import com.android.server.permission.PermissionBpfMap
import com.android.server.permission.PermissionManagerLocal
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.CINNAMON_BUN, codeName = "CinnamonBun")
@RequiresFlagsEnabled(Flags.FLAG_ACCESS_LOCAL_NETWORK_PERMISSION_ENABLED)
class PermissionBpfMapTest {
    @get:Rule val checkFlagsRule = DeviceFlagsValueProvider.createCheckFlagsRule()!!

    private val context = InstrumentationRegistry.getInstrumentation().context
    private val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation

    private val permissionManagerLocal =
        LocalManagerRegistry.getManager(PermissionManagerLocal::class.java)!!
    private val packageManagerInternal =
        LocalServices.getService(PackageManagerInternal::class.java)!!
    private val packageManager = context.packageManager
    private val userManager = context.getSystemService(UserManager::class.java)!!
    private val appOpsManager = context.getSystemService(AppOpsManager::class.java)!!

    private var testApp1Uid: Int = -1
    private var testApp2Uid: Int = -1
    private var testAppInstantUid: Int = -1

    private class TestPermissionBpfMap(
        private val callbackInvocations: MutableList<String>,
        var latch: CountDownLatch,
    ) : PermissionBpfMap {
        var uidsPermissionBitsArray = SparseIntArray()
        var removedUserId = -1
        var removedAppId = -1

        override fun setUidsPermissionBits(uidsPermissionBits: SparseIntArray) {
            if (latch.count == 0L) {
                return
            }
            callbackInvocations.add(SET_UIDS_PERMISSIONS_CALLED)
            uidsPermissionBitsArray = uidsPermissionBits
            latch.countDown()
        }

        override fun removeAppId(appId: Int) {
            callbackInvocations.add(REMOVE_APP_ID_CALLED)
            removedAppId = appId
            latch.countDown()
        }

        override fun removeUser(userId: Int) {
            callbackInvocations.add(REMOVE_USER_CALLED)
            removedUserId = userId
            latch.countDown()
        }
    }

    private fun isNthBitSet(flags: Int, bitIndexToCheck: Int) =
        (flags and (1 shl bitIndexToCheck)) != 0

    private fun isPermissionBitSet(
        permissionBpfMap: TestPermissionBpfMap,
        uid: Int,
        bitIndex: Int,
    ): Boolean {
        assertWithMessage("UID $uid not found in permission BPF map")
            .that(permissionBpfMap.uidsPermissionBitsArray.indexOfKey(uid) >= 0)
            .isTrue()
        return isNthBitSet(permissionBpfMap.uidsPermissionBitsArray.get(uid), bitIndex)
    }

    private fun getAllGrantedPermissionsBits(permissionNames: List<String>) =
        ((1L shl permissionNames.size) - 1).toInt()

    private fun awaitLatch(latch: CountDownLatch) =
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue()

    @Before
    fun setup() {
        testApp1Uid = packageManager.getPackageInfo(TEST_APP_PACKAGE_1, 0).applicationInfo!!.uid
        testApp2Uid = packageManager.getPackageInfo(TEST_APP_PACKAGE_2, 0).applicationInfo!!.uid
        testAppInstantUid =
            packageManager.getPackageInfo(TEST_APP_PACKAGE_INSTANT, 0).applicationInfo!!.uid
    }

    @Test
    fun registerBpfMap_withUnsupportedPermission_throwsIllegalArgumentException() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        assertThrows(IllegalArgumentException::class.java) {
            permissionManagerLocal.registerBpfMap(
                testPermissionBpfMap,
                SUPPORTED_BPF_PERMISSIONS + UNSUPPORTED_BPF_PERMISSION,
            )
        }
    }

    @Test
    fun registerBpfMap_withEmptyPermissions_throwsIllegalArgumentException() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        assertThrows(IllegalArgumentException::class.java) {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, emptyList())
        }
    }

    @Test
    fun registerBpfMap_givenTooManyPermissions_throwsIllegalArgumentException() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        val permissions = List(Int.SIZE_BITS + 1) { Manifest.permission.ACCESS_LOCAL_NETWORK }
        assertThrows(IllegalArgumentException::class.java) {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, permissions)
        }
    }

    @Test
    fun removingUser_triggers_removeUserCallback() {
        val callbackInvocations = mutableListOf<String>()
        val testPermissionBpfMap = TestPermissionBpfMap(callbackInvocations, CountDownLatch(1))

        var userId = -1
        try {
            val userInfo =
                userManager.createUser("TestUser", UserManager.USER_TYPE_FULL_SECONDARY, 0)
            assumeNotNull(userInfo, "The required user creation failed, skipping test")
            userId = userInfo!!.userHandle.identifier

            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)

            testPermissionBpfMap.latch = CountDownLatch(1)
            userManager.removeUser(userId)
            awaitLatch(testPermissionBpfMap.latch)

            assertThat(callbackInvocations).contains(REMOVE_USER_CALLED)
            assertThat(testPermissionBpfMap.removedUserId).isEqualTo(userId)
        } finally {
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            if (userId != -1) {
                userManager.removeUser(userId)
            }
        }
    }

    @Test
    fun uninstallingApp_triggers_removeAppIdCallback() {
        val callbackInvocations = mutableListOf<String>()
        val testPermissionBpfMap = TestPermissionBpfMap(callbackInvocations, CountDownLatch(1))

        try {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)

            testPermissionBpfMap.latch = CountDownLatch(1)
            SystemUtil.runShellCommandOrThrow("pm uninstall $TEST_APP_PACKAGE_1")
            awaitLatch(testPermissionBpfMap.latch)

            assertThat(callbackInvocations).contains(REMOVE_APP_ID_CALLED)
            assertThat(testPermissionBpfMap.removedAppId).isEqualTo(testApp1Uid)
        } finally {
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            SystemUtil.runShellCommandOrThrow("pm install $TEST_APP_APK_1")
        }
    }

    @Test
    fun registerBpfMap_triggers_setUidsPermissionBitsCallback_initially() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))

        try {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)

            assertWithMessage("Initial callback should have at least 4 uids")
                .that(testPermissionBpfMap.uidsPermissionBitsArray.size())
                .isGreaterThan(3)
            assertThat(testPermissionBpfMap.uidsPermissionBitsArray.indexOfKey(testApp1Uid) >= 0)
                .isTrue()
            assertThat(testPermissionBpfMap.uidsPermissionBitsArray.indexOfKey(testApp2Uid) >= 0)
                .isTrue()

            assertRootAndSystemUid(
                context.userId,
                testPermissionBpfMap.uidsPermissionBitsArray,
                SUPPORTED_BPF_PERMISSIONS,
            )
            assertSystemConfigUids(
                context.userId,
                testPermissionBpfMap.uidsPermissionBitsArray,
                SUPPORTED_BPF_PERMISSIONS,
            )
        } finally {
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
        }
    }

    @Test
    fun addingUser_triggers_setUidsPermissionBitsCallback() {
        val callbackInvocations = mutableListOf<String>()
        val testPermissionBpfMap = TestPermissionBpfMap(callbackInvocations, CountDownLatch(1))

        var userId = -1
        try {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)

            testPermissionBpfMap.latch = CountDownLatch(1)

            val userInfo =
                userManager.createUser("TestUser", UserManager.USER_TYPE_FULL_SECONDARY, 0)
            assumeNotNull(userInfo, "The required user creation failed, skipping test")
            userId = userInfo!!.userHandle.identifier

            awaitLatch(testPermissionBpfMap.latch)

            assertWithMessage("Callback should have at least 2 uids")
                .that(testPermissionBpfMap.uidsPermissionBitsArray.size())
                .isGreaterThan(1)

            assertRootAndSystemUid(
                userId,
                testPermissionBpfMap.uidsPermissionBitsArray,
                SUPPORTED_BPF_PERMISSIONS,
            )
            assertSystemConfigUids(
                userId,
                testPermissionBpfMap.uidsPermissionBitsArray,
                SUPPORTED_BPF_PERMISSIONS,
            )
        } finally {
            try {
                if (userId != -1) {
                    testPermissionBpfMap.latch = CountDownLatch(1)
                    userManager.removeUser(userId)
                    awaitLatch(testPermissionBpfMap.latch)
                    assertThat(callbackInvocations).contains(REMOVE_USER_CALLED)
                }
            } finally {
                permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            }
        }
    }

    private fun assertRootAndSystemUid(
        userId: Int,
        uidsPermissionBitsArray: SparseIntArray,
        permissionNames: List<String>,
    ) {
        val rootUid = UserHandle.getUid(userId, Process.ROOT_UID)
        assertThat(uidsPermissionBitsArray.indexOfKey(rootUid) >= 0).isTrue()
        assertThat(uidsPermissionBitsArray.get(rootUid))
            .isEqualTo(getAllGrantedPermissionsBits(permissionNames))

        val systemUid = UserHandle.getUid(userId, Process.SYSTEM_UID)
        assertThat(uidsPermissionBitsArray.indexOfKey(systemUid) >= 0).isTrue()
        assertThat(uidsPermissionBitsArray.get(systemUid))
            .isEqualTo(getAllGrantedPermissionsBits(permissionNames))
    }

    private fun assertSystemConfigUids(
        userId: Int,
        uidsPermissionBitsArray: SparseIntArray,
        permissionNames: List<String>,
    ) {
        val systemPermissions = SystemConfig.getInstance().systemPermissions
        for (i in 0 until systemPermissions.size()) {
            val appId = systemPermissions.keyAt(i)
            val targetUid = UserHandle.getUid(userId, appId)
            if (packageManagerInternal.getPackage(targetUid) != null) {
                continue
            }

            val actualBits = uidsPermissionBitsArray.get(targetUid, 0)
            permissionNames.forEachIndexed { index, permissionName ->
                val shouldBeGranted = permissionName in systemPermissions.valueAt(i)
                val isBitSet = (actualBits and (1 shl index)) != 0
                val expectedState = if (shouldBeGranted) "set" else "unset"
                assertWithMessage(
                        "Permission $permissionName should be $expectedState for UID $targetUid" +
                            " (appId=$appId)"
                    )
                    .that(isBitSet)
                    .isEqualTo(shouldBeGranted)
            }
        }
    }

    @Test
    fun permissionChange_triggers_setUidsPermissionBitsCallback_inCorrectBitOrder() {
        val permissionUnderTest = Manifest.permission.ACCESS_LOCAL_NETWORK
        val permissionsOrderList = buildList {
            add(
                listOf(
                    permissionUnderTest,
                    Manifest.permission.UPDATE_DEVICE_STATS,
                    Manifest.permission.INTERNET,
                )
            )
            add(
                listOf(
                    Manifest.permission.UPDATE_DEVICE_STATS,
                    permissionUnderTest,
                    Manifest.permission.INTERNET,
                )
            )
            add(
                listOf(
                    Manifest.permission.UPDATE_DEVICE_STATS,
                    Manifest.permission.INTERNET,
                    permissionUnderTest,
                )
            )
        }

        permissionsOrderList.forEach { permissionsOrder ->
            val indexOfPermissionUnderTest = permissionsOrder.indexOf(permissionUnderTest)
            val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
            try {
                permissionManagerLocal.registerBpfMap(testPermissionBpfMap, permissionsOrder)
                awaitLatch(testPermissionBpfMap.latch)

                testPermissionBpfMap.latch = CountDownLatch(1)
                uiAutomation.grantRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
                awaitLatch(testPermissionBpfMap.latch)
                assertWithMessage("Permission bit must be set at index $indexOfPermissionUnderTest")
                    .that(
                        isPermissionBitSet(
                            testPermissionBpfMap,
                            testApp1Uid,
                            indexOfPermissionUnderTest,
                        )
                    )
                    .isTrue()

                testPermissionBpfMap.latch = CountDownLatch(1)
                uiAutomation.revokeRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
                awaitLatch(testPermissionBpfMap.latch)
                assertWithMessage(
                        "Permission bit must be unset at index $indexOfPermissionUnderTest"
                    )
                    .that(
                        isPermissionBitSet(
                            testPermissionBpfMap,
                            testApp1Uid,
                            indexOfPermissionUnderTest,
                        )
                    )
                    .isFalse()
            } finally {
                uiAutomation.revokeRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
                permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            }
        }
    }

    @Test
    fun appOpsModeChange_triggers_setUidsPermissionBitsCallback() {
        val permissionUnderTest = Manifest.permission.ACCESS_LOCAL_NETWORK
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        val indexOfPermissionUnderTest = SUPPORTED_BPF_PERMISSIONS.indexOf(permissionUnderTest)

        try {
            uiAutomation.grantRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
            appOpsManager.setUidMode(
                AppOpsManager.OPSTR_ACCESS_LOCAL_NETWORK,
                testApp1Uid,
                AppOpsManager.MODE_IGNORED,
            )

            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)
            assertWithMessage(
                    "Permission bit must be unset when the AppOps mode is ignored initially"
                )
                .that(
                    isPermissionBitSet(
                        testPermissionBpfMap,
                        testApp1Uid,
                        indexOfPermissionUnderTest,
                    )
                )
                .isFalse()

            testPermissionBpfMap.latch = CountDownLatch(1)
            appOpsManager.setUidMode(
                AppOpsManager.OPSTR_ACCESS_LOCAL_NETWORK,
                testApp1Uid,
                AppOpsManager.MODE_ALLOWED,
            )
            awaitLatch(testPermissionBpfMap.latch)
            assertWithMessage("Permission bit must be set when AppOps mode is changed to allowed")
                .that(
                    isPermissionBitSet(
                        testPermissionBpfMap,
                        testApp1Uid,
                        indexOfPermissionUnderTest,
                    )
                )
                .isTrue()

            testPermissionBpfMap.latch = CountDownLatch(1)
            appOpsManager.setUidMode(
                AppOpsManager.OPSTR_ACCESS_LOCAL_NETWORK,
                testApp1Uid,
                AppOpsManager.MODE_IGNORED,
            )
            awaitLatch(testPermissionBpfMap.latch)
            assertWithMessage(
                    "Permission bit must be unset when the AppOps mode is changed to ignored"
                )
                .that(
                    isPermissionBitSet(
                        testPermissionBpfMap,
                        testApp1Uid,
                        indexOfPermissionUnderTest,
                    )
                )
                .isFalse()
        } finally {
            testPermissionBpfMap.latch = CountDownLatch(1)
            appOpsManager.setUidMode(
                AppOpsManager.OPSTR_ACCESS_LOCAL_NETWORK,
                testApp1Uid,
                AppOpsManager.MODE_ALLOWED,
            )
            uiAutomation.revokeRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
            testPermissionBpfMap.latch.await(2, TimeUnit.SECONDS)
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
        }
    }

    @Test
    fun unregisterBpfMap_stopsCallbacks() {
        val callbackInvocations = mutableListOf<String>()
        val testPermissionBpfMap = TestPermissionBpfMap(callbackInvocations, CountDownLatch(1))
        val permissionUnderTest = Manifest.permission.ACCESS_LOCAL_NETWORK

        try {
            permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_BPF_PERMISSIONS)
            awaitLatch(testPermissionBpfMap.latch)

            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)

            testPermissionBpfMap.latch = CountDownLatch(1)
            callbackInvocations.clear()
            uiAutomation.grantRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)

            assertWithMessage("Callbacks should not be invoked for an unregistered BPF map")
                .that(testPermissionBpfMap.latch.await(2, TimeUnit.SECONDS))
                .isFalse()
            assertThat(callbackInvocations).isEmpty()
        } finally {
            testPermissionBpfMap.latch = CountDownLatch(1)
            uiAutomation.revokeRuntimePermission(TEST_APP_PACKAGE_1, permissionUnderTest)
            testPermissionBpfMap.latch.await(2, TimeUnit.SECONDS)
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
        }
    }

    @Test
    fun grantingFullerPermission_updatesBpfMapForBasePermission() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        // INTERACT_ACROSS_USERS_FULL happens to be a role permission and we can grant it as we
        // are in system server process itself.
        packageManager.grantRuntimePermission(
            TEST_APP_PACKAGE_1,
            Manifest.permission.INTERACT_ACROSS_USERS_FULL,
            context.user,
        )

        try {
            permissionManagerLocal.registerBpfMap(
                testPermissionBpfMap,
                SUPPORTED_BPF_FULLER_AND_BASE_PERMISSIONS,
            )
            awaitLatch(testPermissionBpfMap.latch)

            SUPPORTED_BPF_FULLER_AND_BASE_PERMISSIONS.forEachIndexed { index, permission ->
                assertWithMessage(
                        "$permission at bit $index should be set after granting fuller permission"
                    )
                    .that(isPermissionBitSet(testPermissionBpfMap, testApp1Uid, index))
                    .isTrue()
            }

            testPermissionBpfMap.latch = CountDownLatch(1)
            packageManager.revokeRuntimePermission(
                TEST_APP_PACKAGE_1,
                Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                context.user,
            )
            awaitLatch(testPermissionBpfMap.latch)

            SUPPORTED_BPF_FULLER_AND_BASE_PERMISSIONS.forEachIndexed { index, permission ->
                assertWithMessage(
                        "$permission at bit $index should be unset after revoking fuller permission"
                    )
                    .that(isPermissionBitSet(testPermissionBpfMap, testApp1Uid, index))
                    .isFalse()
            }
        } finally {
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            uiAutomation.revokeRuntimePermission(
                TEST_APP_PACKAGE_1,
                Manifest.permission.INTERACT_ACROSS_USERS_FULL,
            )
        }
    }

    @Test
    fun registerBpfMap_deniesNonInstantPermissionForInstantApp() {
        val testPermissionBpfMap = TestPermissionBpfMap(mutableListOf(), CountDownLatch(1))
        val permissionsUnderTest = listOf(INSTANT_APP_PERMISSION, NON_INSTANT_APP_PERMISSION)
        permissionManagerLocal.registerBpfMap(testPermissionBpfMap, permissionsUnderTest)
        try {
            awaitLatch(testPermissionBpfMap.latch)

            permissionsUnderTest.forEachIndexed { index, permission ->
                if (permission == INSTANT_APP_PERMISSION) {
                    assertWithMessage("$permission at bit $index should be set for instant app")
                        .that(isPermissionBitSet(testPermissionBpfMap, testAppInstantUid, index))
                        .isTrue()
                } else {
                    assertWithMessage("$permission at bit $index should be unset for instant app")
                        .that(isPermissionBitSet(testPermissionBpfMap, testAppInstantUid, index))
                        .isFalse()
                }
            }
        } finally {
            permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
        }
    }

    @Test
    fun registerBpfMap_populatesCorrectBitsForAllUids() {
        // Skip on 26Q2; @SdkSuppress fails due to unfinalized CinnamonBun version.
        assumeTrue(Build.VERSION.SDK_INT_FULL > Build.VERSION_CODES_FULL.CINNAMON_BUN)

        // Check flag after version to avoid FlagReadException on older devices.
        assumeTrue(Flags.checkUidPermissionNonInstalledAppsEnabled())

        // Create an additional user to verify grants across users. If creation fails, we don't
        // skip the test as it's still possible to carry out.
        val userInfo =
            userManager.createUser("TestUser", UserManager.USER_TYPE_FULL_SECONDARY, 0)
        val userId = userInfo?.userHandle?.identifier

        val callbackInvocations = mutableListOf<String>()
        val testPermissionBpfMap = TestPermissionBpfMap(callbackInvocations, CountDownLatch(1))
        permissionManagerLocal.registerBpfMap(testPermissionBpfMap, SUPPORTED_ALL_BPF_PERMISSIONS)
        try {
            awaitLatch(testPermissionBpfMap.latch)
            val uidsPermissionBits = testPermissionBpfMap.uidsPermissionBitsArray

            val allAppIds =
                mutableSetOf<Int>().apply {
                    packageManagerInternal.packageStates.values.forEach { this += it.appId }

                    val systemPermissions = SystemConfig.getInstance().systemPermissions
                    for (i in 0 until systemPermissions.size()) {
                        this += systemPermissions.keyAt(i)
                    }

                    this += Process.ROOT_UID
                    this += Process.SYSTEM_UID
                }

            val allUsers = userManager.getUserHandles(false)
            allUsers.forEachIndexed { _, user ->
                val userId = user.identifier
                allAppIds.forEachIndexed { _, appId ->
                    val uid = UserHandle.getUid(userId, appId)
                    val actualBits = uidsPermissionBits.get(uid, 0)
                    val uidName = packageManager.getPackagesForUid(uid)?.first()
                        ?: packageManager.getNameForUid(uid)

                    SUPPORTED_ALL_BPF_PERMISSIONS.forEachIndexed { index, permissionName ->
                        val expectedGranted =
                            context.checkPermission(permissionName, Process.INVALID_PID, uid) ==
                                PackageManager.PERMISSION_GRANTED
                        val actualGranted = (actualBits and (1 shl index)) != 0
                        assertWithMessage(
                                "Grant for the permission $permissionName mismatch for UID $uid (appId=$appId, userId=$userId uidName=$uidName)"
                            )
                            .that(actualGranted)
                            .isEqualTo(expectedGranted)
                    }
                }
            }

            // Also check if there are any UIDs in the map that we didn't expect
            for (i in 0 until uidsPermissionBits.size()) {
                val uid = uidsPermissionBits.keyAt(i)
                val userId = UserHandle.getUserId(uid)
                val appId = UserHandle.getAppId(uid)
                if (allUsers.none { it.identifier == userId }) {
                    assertWithMessage("BPF map contains UID $uid for non-existent user $userId")
                        .that(uidsPermissionBits.valueAt(i))
                        .isEqualTo(0)
                    continue
                }
                if (appId !in allAppIds) {
                    assertWithMessage("BPF map contains UID $uid for unexpected app ID $appId")
                        .that(uidsPermissionBits.valueAt(i))
                        .isEqualTo(0)
                }
            }
        } finally {
            try {
                if (userId != null) {
                    testPermissionBpfMap.latch = CountDownLatch(1)
                    userManager.removeUser(userId)
                    awaitLatch(testPermissionBpfMap.latch)
                    assertThat(callbackInvocations).contains(REMOVE_USER_CALLED)
                }
            } finally {
                permissionManagerLocal.unregisterBpfMap(testPermissionBpfMap)
            }
        }
    }

    companion object {
        private const val TEST_APP_PACKAGE_1 = "android.permission.cts_root.permission.bpf.map.app1"
        private const val TEST_APP_PACKAGE_2 = "android.permission.cts_root.permission.bpf.map.app2"
        private const val TEST_APP_PACKAGE_INSTANT =
            "android.permission.cts_root.permission.bpf.map.instant"
        private const val TEST_APP_APK_1 =
            "/data/local/tmp/cts-root-permission/CtsRootPermissionBpfMapApp1.apk"

        private const val SET_UIDS_PERMISSIONS_CALLED = "setUidsPermissions"
        private const val REMOVE_APP_ID_CALLED = "removeAppId"
        private const val REMOVE_USER_CALLED = "removeUser"

        private const val UNSUPPORTED_BPF_PERMISSION = Manifest.permission.RECORD_AUDIO
        private const val INSTANT_APP_PERMISSION = Manifest.permission.INTERNET
        private const val NON_INSTANT_APP_PERMISSION = Manifest.permission.USE_LOOPBACK_INTERFACE

        private val SUPPORTED_BPF_PERMISSIONS =
            listOf(
                Manifest.permission.ACCESS_LOCAL_NETWORK,
                Manifest.permission.UPDATE_DEVICE_STATS,
                Manifest.permission.INTERNET,
            )

        private val SUPPORTED_ALL_BPF_PERMISSIONS =
            listOf(
                Manifest.permission.INTERNET,
                Manifest.permission.ACCESS_LOCAL_NETWORK,
                Manifest.permission.UPDATE_DEVICE_STATS,
                Manifest.permission.USE_LOOPBACK_INTERFACE,
                Manifest.permission.FORCE_USE_LOOPBACK_INTERFACE,
                Manifest.permission.INTERACT_ACROSS_PROFILES,
                Manifest.permission.INTERACT_ACROSS_USERS,
                Manifest.permission.INTERACT_ACROSS_USERS_FULL,
                android.net.NetworkStack.PERMISSION_MAINLINE_NETWORK_STACK,
                Manifest.permission.ACCESS_NETWORK_STATE,
            )

        private val SUPPORTED_BPF_FULLER_AND_BASE_PERMISSIONS =
            listOf(
                Manifest.permission.INTERACT_ACROSS_USERS,
                Manifest.permission.INTERACT_ACROSS_USERS_FULL,
            )
    }
}
