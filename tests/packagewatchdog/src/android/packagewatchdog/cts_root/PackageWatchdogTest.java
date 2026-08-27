/*
 * Copyright (C) 2021 The Android Open Source Project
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

package android.packagewatchdog.cts;

import static com.android.server.PackageWatchdog.MITIGATION_RESULT_SUCCESS;

import static com.google.common.truth.Truth.assertThat;

import android.content.Context;
import android.content.pm.VersionedPackage;
import android.test.UiThreadTest;

import androidx.test.platform.app.InstrumentationRegistry;

import com.android.server.PackageWatchdog;

import org.junit.After;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class PackageWatchdogTest {

    private PackageWatchdog mPackageWatchdog;
    private Context mContext;

    private static final String APP_A = "com.app.a";
    private static final String APP_B = "com.app.b";
    private static final int VERSION_CODE = 1;
    private static final long SHORT_DURATION = TimeUnit.MINUTES.toMillis(5);
    private static final int FAILURE_COUNT_THRESHOLD = 5;

    private CountDownLatch mLatch1, mLatch2;
    private TestObserver mTestObserver1, mTestObserver2;
    private String mObserverName1, mObserverName2;

    @Rule
    public TestName mTestName = new TestName();

    @Before
    @UiThreadTest
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getContext();
        mPackageWatchdog = PackageWatchdog.getInstance(mContext);
        mLatch1 = new CountDownLatch(1);
        mLatch2 = new CountDownLatch(1);

        // Use unique observer names for each test to avoid race between
        // observer unregistration (asynchronous) in the test cleanup and the
        // observer registration (synchronous) in the subsequent test.
        mObserverName1 = "observer-1-" + mTestName.getMethodName();
        mObserverName2 = "observer-2-" + mTestName.getMethodName();
    }

    @After
    public void tearDown() {
        if (mTestObserver1 != null) {
            mPackageWatchdog.unregisterHealthObserver(mTestObserver1);
        }
        if (mTestObserver2 != null) {
            mPackageWatchdog.unregisterHealthObserver(mTestObserver2);
        }
    }

    @Test
    public void testAppCrashIsMitigated() throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        mTestObserver1 = new TestObserver(mObserverName1, latch);
        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(List.of(APP_A), SHORT_DURATION, mTestObserver1);
        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A,
                VERSION_CODE)), PackageWatchdog.FAILURE_REASON_APP_CRASH);
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mTestObserver1.mMitigatedPackages).isEqualTo(List.of(APP_A));
    }

    /** Test that nothing happens if an app crashes that is not watched by any observer.*/
    @Test
    public void testAppCrashWithoutObserver() throws Exception {
        mTestObserver1 = new TestObserver(mObserverName1, mLatch1);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver1);
        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_B,
                VERSION_CODE)), PackageWatchdog.FAILURE_REASON_APP_CRASH);

        // Small break to allow failure to be noted.
        Thread.sleep(1000);
        assertThat(mTestObserver1.mMitigatedPackages).isEmpty();
    }

    /**
     * Test that multiple observers may register to watch certain packages and that they receive
     * the correct callbacks.
     */
    @Test
    public void testRegisteringMultipleObservers() throws Exception {
        mTestObserver1 = new TestObserver(mObserverName1, mLatch1);
        mTestObserver2 = new TestObserver(mObserverName2, mLatch2);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver1);
        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver2);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A, APP_B), SHORT_DURATION,
                mTestObserver2);
        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A, VERSION_CODE),
                new VersionedPackage(APP_B, VERSION_CODE)),
                PackageWatchdog.FAILURE_REASON_APP_CRASH);
        assertThat(mLatch1.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mLatch2.await(5, TimeUnit.SECONDS)).isTrue();

        // The failed packages should be the same as the registered ones to ensure registration is
        // done successfully
        assertThat(mTestObserver1.mHealthCheckFailedPackages).containsExactly(APP_A);
        assertThat(mTestObserver2.mHealthCheckFailedPackages).containsExactly(APP_A, APP_B);
    }


    /**
     * Test that an unregistered observer is not notified for a failing package it previous
     * observed.
     */
    @Test
    public void testUnregistration() throws Exception {
        mTestObserver1 = new TestObserver(mObserverName1);
        mTestObserver2 = new TestObserver(mObserverName2, mLatch2);
        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver2);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver2);
        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver1);

        mPackageWatchdog.unregisterHealthObserver(mTestObserver1);

        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A,
                VERSION_CODE)), PackageWatchdog.FAILURE_REASON_APP_CRASH);

        assertThat(mLatch2.await(1, TimeUnit.MINUTES)).isTrue();


        assertThat(mTestObserver1.mHealthCheckFailedPackages).isEmpty();
        assertThat(mTestObserver2.mHealthCheckFailedPackages).containsExactly(APP_A);

    }

    /**
     * Test package failure under threshold does not notify observers
     */
    @Test
    public void testNoPackageFailureBeforeThreshold() throws Exception {
        mTestObserver1 = new TestObserver(mObserverName1);
        mTestObserver2 = new TestObserver(mObserverName2);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver2);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver2);
        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver1);

        for (int i = 0; i < FAILURE_COUNT_THRESHOLD - 1; i++) {
            mPackageWatchdog.notifyPackageFailure(Arrays.asList(
                    new VersionedPackage(APP_A, VERSION_CODE)),
                    PackageWatchdog.FAILURE_REASON_UNKNOWN);
        }

        // Small break to allow failure to be noted.
        Thread.sleep(1000);

        // Verify that observers are not notified
        assertThat(mTestObserver1.mHealthCheckFailedPackages).isEmpty();
        assertThat(mTestObserver2.mHealthCheckFailedPackages).isEmpty();
    }

    /** Test that observers execute correctly for failures reasons that skip thresholding. */
    @Test
    @Ignore("b/354112511")
    public void testImmediateFailures() throws Exception {
        mLatch1 = new CountDownLatch(2);
        mTestObserver1 = new TestObserver(mObserverName1, mLatch1);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_A), SHORT_DURATION,
                mTestObserver1);

        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A, VERSION_CODE)),
                PackageWatchdog.FAILURE_REASON_EXPLICIT_HEALTH_CHECK);
        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_B, VERSION_CODE)),
                PackageWatchdog.FAILURE_REASON_NATIVE_CRASH);

        assertThat(mLatch1.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mTestObserver1.mMitigatedPackages).containsExactly(APP_A, APP_B);
    }

    /**
     * Test that a persistent observer will mitigate failures if it wishes to observe a package.
     */
    @Test
    public void testPersistentObserverWatchesPackage() throws Exception {
        mTestObserver1 = new TestObserver(mObserverName1, mLatch1);
        mTestObserver1.setPersistent(true);
        mTestObserver1.setMayObservePackages(true);

        mTestObserver2 = new TestObserver(mObserverName2, mLatch2);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_B), SHORT_DURATION,
                mTestObserver1);

        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A,
                VERSION_CODE)), PackageWatchdog.FAILURE_REASON_APP_CRASH);
        assertThat(mLatch1.await(5, TimeUnit.SECONDS)).isTrue();

        // Persistent observer will observe the failing package.
        assertThat(mTestObserver1.mHealthCheckFailedPackages).containsExactly(APP_A);

        // A non-persistent observer will not observe the failing package.
        assertThat(mTestObserver2.mHealthCheckFailedPackages).isEmpty();
    }

    /**
     * Test that a persistent observer will not mitigate failures if it does not wish to observe
     * a given package.
     */
    @Test
    public void testPersistentObserverDoesNotWatchPackage() {
        mTestObserver1 = new TestObserver(mObserverName1);
        mTestObserver1.setPersistent(true);
        mTestObserver1.setMayObservePackages(false);

        mPackageWatchdog.registerHealthObserver(mContext.getMainExecutor(), mTestObserver1);
        mPackageWatchdog.startExplicitHealthCheck(Arrays.asList(APP_B), SHORT_DURATION,
                mTestObserver1);

        raiseFatalFailure(Arrays.asList(new VersionedPackage(APP_A,
                VERSION_CODE)), PackageWatchdog.FAILURE_REASON_UNKNOWN);
        assertThat(mTestObserver1.mHealthCheckFailedPackages).isEmpty();
    }

    private void raiseFatalFailure(List<VersionedPackage> failingPackages, int failureReason) {
        int failureCount = FAILURE_COUNT_THRESHOLD;
        if (failureReason == PackageWatchdog.FAILURE_REASON_NATIVE_CRASH
                || failureReason == PackageWatchdog.FAILURE_REASON_EXPLICIT_HEALTH_CHECK) {
            failureCount = 1;
        }
        for (int i = 0; i < failureCount; i++) {
            mPackageWatchdog.notifyPackageFailure(failingPackages, failureReason);
        }
        try {
            // Wait for DEFAULT_MITIGATION_WINDOW_MS before applying another mitigation
            Thread.sleep(TimeUnit.SECONDS.toMillis(6));
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }

    private static class TestObserver implements PackageWatchdog.PackageHealthObserver {
        private final String mName;
        private final int mImpact;
        private boolean mIsPersistent = true;
        private boolean mMayObservePackages = false;
        final List<String> mMitigatedPackages = new ArrayList<>();
        final List<String> mHealthCheckFailedPackages = new ArrayList<>();
        private final CountDownLatch mLatch;

        TestObserver(String name, CountDownLatch latch) {
            mName = name;
            mLatch = latch;
            mImpact = PackageWatchdog.PackageHealthObserverImpact.USER_IMPACT_LEVEL_30;
        }

        TestObserver(String name) {
            mName = name;
            mLatch = new CountDownLatch(1);
            mImpact = PackageWatchdog.PackageHealthObserverImpact.USER_IMPACT_LEVEL_30;
        }

        public int onHealthCheckFailed(VersionedPackage versionedPackage, int failureReason,
                int mitigationCount) {
            mHealthCheckFailedPackages.add(versionedPackage.getPackageName());
            return mImpact;
        }

        public int onExecuteHealthCheckMitigation(VersionedPackage versionedPackage,
                int failureReason, int mitigationCount) {
            mMitigatedPackages.add(versionedPackage.getPackageName());
            mLatch.countDown();
            return MITIGATION_RESULT_SUCCESS;
        }

        public String getUniqueIdentifier() {
            return mName;
        }

        public int onBootLoop(int level) {
            return mImpact;
        }

        public int onExecuteBootLoopMitigation(int level) {
            return MITIGATION_RESULT_SUCCESS;
        }

        public boolean isPersistent() {
            return mIsPersistent;
        }

        public boolean mayObservePackage(String packageName) {
            return mMayObservePackages;
        }

        private void setPersistent(boolean isPersistent) {
            mIsPersistent = isPersistent;
        }

        private void setMayObservePackages(boolean mayObservePackages) {
            mMayObservePackages = mayObservePackages;
        }
    }
}
