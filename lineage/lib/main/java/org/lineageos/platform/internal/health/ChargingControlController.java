/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.platform.internal.health;

import static lineageos.health.HealthInterface.MODE_AUTO;
import static lineageos.health.HealthInterface.MODE_LIMIT;
import static lineageos.health.HealthInterface.MODE_MANUAL;
import static lineageos.health.HealthInterface.MODE_NONE;

import static org.lineageos.platform.internal.health.Util.getTimeMillisFromSecondOfDay;
import static org.lineageos.platform.internal.health.Util.msToString;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.text.format.DateUtils;
import android.util.Log;

import lineageos.providers.LineageSettings;

import org.lineageos.platform.internal.R;
import org.lineageos.platform.internal.health.ccprovider.ChargingControlProvider;
import org.lineageos.platform.internal.health.ccprovider.Deadline;
import org.lineageos.platform.internal.health.ccprovider.Limit;
import org.lineageos.platform.internal.health.ccprovider.Toggle;

import vendor.lineage.health.ChargingControlSupportedMode;
import vendor.lineage.health.IChargingControl;

import java.io.PrintWriter;

public class ChargingControlController extends LineageHealthFeature {
    // Who asked for bypass charging
    static final int BYPASS_USER = 1;
    static final int BYPASS_GAME = 1 << 1;

    // The battery is always charged up to this level, even if charging is on hold
    private static final int MIN_HOLD_LEVEL = 20;
    private static final int NO_HOLD = -1;

    // Battery temperatures in tenths of a degree Celsius
    private static final int HEAT_PAUSE_TEMP = 430;
    private static final int HEAT_RESUME_TEMP = 400;

    private final IChargingControl mChargingControl;
    private final ContentResolver mContentResolver;
    private ChargingControlNotification mChargingNotification;
    private LineageHealthBatteryBroadcastReceiver mBattReceiver;
    private BroadcastReceiver mAlarmBroadcastReceiver;
    private boolean mIsMonitoring = false;

    // Defaults
    private boolean mDefaultEnabled = false;
    private int mDefaultMode;
    private int mDefaultLimit;
    private int mDefaultStartTime;
    private int mDefaultTargetTime;

    // Settings uris
    private final Uri MODE_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_MODE);
    private final Uri LIMIT_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_LIMIT);
    private final Uri ENABLED_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_ENABLED);
    private final Uri START_TIME_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_START_TIME);
    private final Uri TARGET_TIME_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_TARGET_TIME);
    private final Uri HEAT_PAUSE_URI = LineageSettings.System.getUriFor(
            LineageSettings.System.CHARGING_CONTROL_HEAT_PAUSE);

    // Internal state
    private float mBatteryPct;
    private boolean mIsPowerConnected;
    private boolean mIsPlugged;
    private boolean mIsControlCancelledOnce;
    private int mBatteryTemp;

    // Bypass charging. Not saved, so a reboot always goes back to normal charging.
    private final Object mBypassLock = new Object();
    private volatile int mBypassReasons;
    private volatile int mBypassLevel = NO_HOLD;
    private int mHeatLevel = NO_HOLD;

    // Current selected provider
    private ChargingControlProvider mCurrentProvider;
    private Deadline mDeadline;
    private Limit mLimit;
    private Toggle mToggle;
    // Keeps the battery at a level, for bypass charging and the heat pause
    private ChargingControlProvider mHoldProvider;

    public ChargingControlController(Context context, Handler handler) {
        super(context, handler);

        mContentResolver = mContext.getContentResolver();
        mChargingControl = IChargingControl.Stub.asInterface(
                ServiceManager.waitForDeclaredService(
                        IChargingControl.DESCRIPTOR + "/default"));

        if (mChargingControl == null) {
            Log.i(TAG, "Lineage Health HAL not found");
            return;
        }

        mChargingNotification = new ChargingControlNotification(context, this, handler);

        mDefaultEnabled = mContext.getResources().getBoolean(
                R.bool.config_chargingControlEnabled);
        mDefaultMode = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlMode);
        mDefaultStartTime = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlStartTime);
        mDefaultTargetTime = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlTargetTime);
        mDefaultLimit = mContext.getResources().getInteger(
                R.integer.config_defaultChargingControlLimit);

        // Set up charging control providers
        mDeadline = new Deadline(mChargingControl, mContext);
        mLimit = new Limit(mChargingControl, mContext);
        mToggle = new Toggle(mChargingControl, mContext);

        mHoldProvider = getProviderForMode(MODE_LIMIT);
        if (mHoldProvider == mToggle && mToggle.requiresBatteryLevelMonitoring()) {
            // Without bypass support this turns the charger off, and the battery drains
            mHoldProvider = null;
        }
        mCurrentProvider = getProviderForMode(getMode());
        if (mCurrentProvider == null) {
            if (mLimit.isSupported()) {
                mCurrentProvider = mLimit;
            } else if (mToggle.isSupported()) {
                mCurrentProvider = mToggle;
            } else if (mDeadline.isSupported()) {
                mCurrentProvider = mDeadline;
            } else {
                Log.wtf(TAG, "No charging control provider is supported");
            }
        }
    }

    @Override
    public boolean isSupported() {
        return mChargingControl != null;
    }

    public boolean isEnabled() {
        return LineageSettings.System.getInt(mContentResolver,
                LineageSettings.System.CHARGING_CONTROL_ENABLED, 0) != 0;
    }

    public boolean setEnabled(boolean enabled) {
        putBoolean(LineageSettings.System.CHARGING_CONTROL_ENABLED, enabled);
        return true;
    }

    public int getMode() {
        return LineageSettings.System.getInt(mContentResolver,
                LineageSettings.System.CHARGING_CONTROL_MODE,
                mDefaultMode);
    }

    public boolean setMode(int mode) {
        if (mode < MODE_NONE || mode > MODE_LIMIT) {
            return false;
        }

        final ChargingControlProvider provider = getProviderForMode(mode);
        if (provider == null) {
            return false;
        }

        mCurrentProvider = provider;
        putInt(LineageSettings.System.CHARGING_CONTROL_MODE, mode);
        return true;
    }

    ChargingControlProvider getProviderForMode(int mode) {
        if (mode < MODE_NONE || mode > MODE_LIMIT) {
            return null;
        }

        if (mode == MODE_LIMIT) {
            if (mLimit.isSupported()) {
                return mLimit;
            }
            if (mToggle.isSupported()) {
                return mToggle;
            }
        } else if (mode == MODE_AUTO || mode == MODE_MANUAL) {
            if (mDeadline.isSupported()) {
                return mDeadline;
            }
            if (mLimit.isSupported()) {
                return mLimit;
            }
            if (mToggle.isSupported()) {
                return mToggle;
            }
        }

        return null;
    }

    public int getStartTime() {
        return LineageSettings.System.getInt(mContentResolver,
                LineageSettings.System.CHARGING_CONTROL_START_TIME,
                mDefaultStartTime);
    }

    public boolean setStartTime(int time) {
        if (time < 0 || time > 24 * 60 * 60) {
            return false;
        }

        putInt(LineageSettings.System.CHARGING_CONTROL_START_TIME, time);
        return true;
    }

    public int getTargetTime() {
        return LineageSettings.System.getInt(mContentResolver,
                LineageSettings.System.CHARGING_CONTROL_TARGET_TIME,
                mDefaultTargetTime);
    }

    public boolean setTargetTime(int time) {
        if (time < 0 || time > 24 * 60 * 60) {
            return false;
        }

        putInt(LineageSettings.System.CHARGING_CONTROL_TARGET_TIME, time);
        return true;
    }

    public int getLimit() {
        return LineageSettings.System.getInt(mContentResolver,
                LineageSettings.System.CHARGING_CONTROL_LIMIT,
                mDefaultLimit);
    }

    public boolean setLimit(int limit) {
        if (limit < 0 || limit > 100) {
            return false;
        }

        putInt(LineageSettings.System.CHARGING_CONTROL_LIMIT, limit);
        return true;
    }

    public boolean isBypassSupported() {
        return mHoldProvider != null
                && isChargingModeSupported(ChargingControlSupportedMode.BYPASS);
    }

    public boolean isBypassEnabled() {
        return mBypassReasons != 0;
    }

    /** The level the battery is kept at, or -1 until a charger is connected. */
    public int getBypassLevel() {
        return mBypassLevel;
    }

    /**
     * Keeps the battery at its current level and powers the device from the charger.
     * {@link #BYPASS_USER} ends when the charger is unplugged, {@link #BYPASS_GAME} when the
     * game does. Turning it off as the user also turns it off for the running game.
     */
    public boolean setBypassEnabled(int reason, boolean enabled) {
        if (mHoldProvider == null) {
            return false;
        }

        synchronized (mBypassLock) {
            final int reasons;
            if (enabled) {
                reasons = mBypassReasons | reason;
            } else if (reason == BYPASS_USER) {
                reasons = 0;
            } else {
                reasons = mBypassReasons & ~reason;
            }
            if (reasons == mBypassReasons) {
                return true;
            }
            mBypassReasons = reasons;
            if (reasons == 0) {
                mBypassLevel = NO_HOLD;
            }
        }

        mHandler.post(this::handleSettingChange);
        return true;
    }

    public boolean isHeatPauseEnabled() {
        return getBoolean(LineageSettings.System.CHARGING_CONTROL_HEAT_PAUSE, false);
    }

    public boolean setHeatPauseEnabled(boolean enabled) {
        if (mHoldProvider == null) {
            return false;
        }

        putBoolean(LineageSettings.System.CHARGING_CONTROL_HEAT_PAUSE, enabled);
        return true;
    }

    public boolean reset() {
        return setEnabled(mDefaultEnabled) && setMode(mDefaultMode) && setLimit(mDefaultLimit)
                && setStartTime(mDefaultStartTime) && setTargetTime(mDefaultTargetTime);
    }

    private void updateBatteryInfo(Intent intent) {
        int battStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int battPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);

        final boolean wasPlugged = mIsPlugged;
        mIsPlugged = battPlugged != 0;
        if (wasPlugged && !mIsPlugged) {
            onUnplugged();
        }

        if (battStatus == BatteryManager.BATTERY_STATUS_FULL) {
            mIsControlCancelledOnce = false;
        }

        if (mCurrentProvider.requiresBatteryLevelMonitoring()) {
            mIsPowerConnected = true;
        } else {
            mIsPowerConnected =
                    battPlugged != 0 || (battStatus != BatteryManager.BATTERY_STATUS_DISCHARGING &&
                            battStatus != BatteryManager.BATTERY_STATUS_UNKNOWN);
        }

        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level == -1 || scale == -1) {
            return;
        }

        mBatteryPct = level * 100 / (float) scale;
        mBatteryTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        updateHoldLevels();

        Log.i(TAG, "mIsPowerConnected: " + mIsPowerConnected + ", mBatteryPct: " + mBatteryPct);
    }

    private void onUnplugged() {
        // Cancelling once only applies to the charger that was connected
        mIsControlCancelledOnce = false;
        mHeatLevel = NO_HOLD;

        synchronized (mBypassLock) {
            mBypassLevel = NO_HOLD;
            if ((mBypassReasons & BYPASS_USER) == 0) {
                return;
            }
            mBypassReasons &= ~BYPASS_USER;
        }
        Log.i(TAG, "Charger unplugged, bypass charging is off");
        mHandler.post(this::handleSettingChange);
    }

    private void updateHoldLevels() {
        if (!mIsPlugged) {
            return;
        }

        final int currentLevel = Math.max((int) mBatteryPct, MIN_HOLD_LEVEL);

        synchronized (mBypassLock) {
            if (mBypassReasons != 0 && mBypassLevel == NO_HOLD) {
                mBypassLevel = currentLevel;
                Log.i(TAG, "Bypass charging, holding at " + mBypassLevel);
            }
        }

        if (!isHeatPauseEnabled()) {
            mHeatLevel = NO_HOLD;
        } else if (mHeatLevel == NO_HOLD && mBatteryTemp >= HEAT_PAUSE_TEMP) {
            mHeatLevel = currentLevel;
            Log.i(TAG, "Battery is hot, holding at " + mHeatLevel);
        } else if (mHeatLevel != NO_HOLD && mBatteryTemp <= HEAT_RESUME_TEMP) {
            mHeatLevel = NO_HOLD;
            Log.i(TAG, "Battery has cooled down");
        }
    }

    /** The lowest level that bypass charging or the heat pause wants to stay at. */
    private int getHoldLevel() {
        final int bypassLevel = mBypassLevel;
        if (bypassLevel == NO_HOLD) {
            return mHeatLevel;
        }
        return mHeatLevel == NO_HOLD ? bypassLevel : Math.min(bypassLevel, mHeatLevel);
    }

    private boolean needsBatteryMonitoring() {
        return isEnabled() || isBypassEnabled() || (mHoldProvider != null && isHeatPauseEnabled());
    }

    private void updateBatteryInfo() {
        IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batteryStatus = mContext.registerReceiver(null, ifilter, Context.RECEIVER_EXPORTED);
        if (batteryStatus == null) {
            Log.e(TAG, "batteryStatus is NULL!");
            return;
        }
        updateBatteryInfo(batteryStatus);
    }

    @Override
    public void onStart() {
        if (mCurrentProvider == null || mChargingControl == null) {
            return;
        }

        // Register setting observer
        registerSettings(MODE_URI, LIMIT_URI, ENABLED_URI, START_TIME_URI, TARGET_TIME_URI,
                HEAT_PAUSE_URI);

        // Settings, battery and alarm callbacks all run on mHandler; racing them across
        // threads unregistered the alarm receiver twice and crashed system_server.
        mHandler.post(this::handleSettingChange);
    }

    public boolean isChargingModeSupported(int mode) {
        try {
            return isSupported() && (mChargingControl.getSupportedMode() & mode) != 0;
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    protected void resetInternalState() {
        if (mCurrentProvider == null) {
            return;
        }

        mIsControlCancelledOnce = false;
        mChargingNotification.cancel();

        mCurrentProvider.reset();
    }

    protected void setChargingCancelledOnce() {
        if (mCurrentProvider == null) {
            return;
        }

        mIsControlCancelledOnce = true;

        if (mCurrentProvider.requiresBatteryLevelMonitoring()) {
            IntentFilter disconnectFilter = new IntentFilter(
                    Intent.ACTION_POWER_DISCONNECTED);

            // Register a one-time receiver that resets internal state on power
            // disconnection
            mContext.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    Log.i(TAG, "Power disconnected, reset internal states");
                    resetInternalState();
                    mContext.unregisterReceiver(this);
                }
            }, disconnectFilter, null, mHandler);
        }

        disableProviders();
        mChargingNotification.cancel();
    }

    private void onPowerConnected() {
        if (mBattReceiver == null) {
            mBattReceiver = new LineageHealthBatteryBroadcastReceiver();
        } else {
            mContext.unregisterReceiver(mBattReceiver);
        }
        IntentFilter battFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        mContext.registerReceiver(mBattReceiver, battFilter, null, mHandler);
    }

    private void onPowerDisconnected() {
        if (mBattReceiver != null) {
            mContext.unregisterReceiver(mBattReceiver);
            mBattReceiver = null;
        }

        // On disconnected, reset internal state
        resetInternalState();
    }

    private void onPowerStatus(boolean enable) {
        // Don't do anything if it is not enabled
        if (!isEnabled()) {
            return;
        }

        if (enable) {
            onPowerConnected();
            updateChargeControl();
        } else {
            onPowerDisconnected();
        }
    }

    private ChargeTime getChargeTime() {
        // Get duration to target full time
        final long currentTime = System.currentTimeMillis();
        Log.i(TAG, "Current time is " + msToString(mContext, currentTime));
        long targetTime = 0, startTime = currentTime;
        int mode = getMode();

        if (mode == MODE_AUTO) {
            // Use alarm as the target time. Maybe someday we can use a model.
            AlarmManager m = mContext.getSystemService(AlarmManager.class);
            if (m == null) {
                Log.e(TAG, "Failed to get alarm service!");
                mChargingNotification.cancel();
                return null;
            }
            AlarmManager.AlarmClockInfo alarmClockInfo = m.getNextAlarmClock();
            if (alarmClockInfo == null) {
                // We didn't find an alarm. Clear waiting flags because we can't predict anyway
                Log.w(TAG, "No alarm found, auto charging control has no effect");
                mChargingNotification.cancel();
                return null;
            }
            targetTime = alarmClockInfo.getTriggerTime();

            // Start time is 9 hours before the alarm
            startTime = targetTime - DateUtils.HOUR_IN_MILLIS * 9;
        } else if (mode == MODE_MANUAL) {
            // User manually controlled time
            startTime = getTimeMillisFromSecondOfDay(getStartTime());
            targetTime = getTimeMillisFromSecondOfDay(getTargetTime());

            if (startTime > targetTime) {
                if (currentTime > targetTime) {
                    targetTime += DateUtils.DAY_IN_MILLIS;
                } else {
                    startTime -= DateUtils.DAY_IN_MILLIS;
                }
            } else if (currentTime >= targetTime) {
                startTime += DateUtils.DAY_IN_MILLIS;
                targetTime += DateUtils.DAY_IN_MILLIS;
            }
        } else {
            Log.e(TAG, "invalid charging control mode " + mode);
            return null;
        }

        Log.i(TAG, "Got target time " + msToString(mContext, targetTime)
                + ", start time " + msToString(mContext, startTime)
                + ", current time " + msToString(mContext, currentTime));
        Log.i(TAG, "Raw: " + targetTime + ", " + startTime + ", " + currentTime);

        return new ChargeTime(startTime, targetTime);
    }

    protected void updateChargeControl() {
        if (mCurrentProvider == null) {
            return;
        }

        final int holdLevel = getHoldLevel();
        if ((!isEnabled() && holdLevel == NO_HOLD) || mIsControlCancelledOnce
                || !mIsPowerConnected) {
            disableProviders();
            mChargingNotification.cancel();
            return;
        }

        int mode = getMode();
        int limit = getLimit();

        if (holdLevel != NO_HOLD) {
            if (mCurrentProvider != mHoldProvider) {
                mCurrentProvider.disable();
            }
            mHoldProvider.enable();
            mHoldProvider.update(mBatteryPct, isEnabled() && mode == MODE_LIMIT
                    ? Math.min(holdLevel, limit) : holdLevel);
            // Bypass charging was asked for, only explain the pause that was not
            if (mHeatLevel != NO_HOLD && !isBypassEnabled()) {
                mChargingNotification.postHeatPause();
            } else {
                mChargingNotification.cancel();
            }
            return;
        }

        if (mHoldProvider != null && mHoldProvider != mCurrentProvider) {
            mHoldProvider.disable();
        }

        mCurrentProvider.enable();

        if (mode == MODE_LIMIT) {
            if (mCurrentProvider.update(mBatteryPct, limit) && mIsPlugged) {
                mChargingNotification.post(limit, mBatteryPct >= limit);
            } else {
                mChargingNotification.cancel();
            }
        } else {
            ChargeTime chargeTime = getChargeTime();
            if (chargeTime != null) {
                if (mCurrentProvider.update(mBatteryPct, chargeTime.getStartTime(),
                        chargeTime.getTargetTime(), mode)) {
                    mChargingNotification.post(chargeTime.getTargetTime(),
                            mBatteryPct == 100);
                } else {
                    mChargingNotification.cancel();
                }
            }
        }

        if (mode == MODE_AUTO) {
            if (mAlarmBroadcastReceiver == null) {
                IntentFilter alarmChangedFilter = new IntentFilter(
                        android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
                mAlarmBroadcastReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        Log.i(TAG, "Alarm changed, update charge times");
                        updateChargeControl();
                    }
                };
                mContext.registerReceiver(mAlarmBroadcastReceiver, alarmChangedFilter, null,
                        mHandler);
            }
        } else {
            if (mAlarmBroadcastReceiver != null) {
                mContext.unregisterReceiver(mAlarmBroadcastReceiver);
                mAlarmBroadcastReceiver = null;
            }
        }
    }

    private void disableProviders() {
        mCurrentProvider.disable();
        if (mHoldProvider != null) {
            mHoldProvider.disable();
        }
    }

    /**
     * Whether the current charging control mode supports supports the mode.
     * Available modes:
     *     - ${@link lineageos.health.HealthInterface#MODE_AUTO}
     *     - ${@link lineageos.health.HealthInterface#MODE_MANUAL}
     *     - ${@link lineageos.health.HealthInterface#MODE_LIMIT}
     */
    private boolean isProvideSupportCCMode(int mode) {
        if (mCurrentProvider == null) {
            return false;
        }

        return mCurrentProvider.isChargingControlModeSupported(mode);
    }

    private void handleSettingChange() {
        int mode = getMode();

        if (mIsMonitoring != needsBatteryMonitoring()) {
            mIsMonitoring = !mIsMonitoring;

            if (mIsMonitoring) {
                // Nobody told us if the charger was unplugged in the meantime
                mIsPlugged = false;
                if (mBattReceiver == null) {
                    mBattReceiver = new LineageHealthBatteryBroadcastReceiver();
                } else {
                    mContext.unregisterReceiver(mBattReceiver);
                }
                IntentFilter battFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
                mContext.registerReceiver(mBattReceiver, battFilter, null, mHandler);
                Log.i(TAG, "Enabled charging control, start monitoring battery");
            } else {
                if (mBattReceiver != null) {
                    mContext.unregisterReceiver(mBattReceiver);
                    mBattReceiver = null;
                }
                Log.i(TAG, "Disabled charging control, stop monitoring battery");
            }
        }

        if (!isProvideSupportCCMode(mode)) {
            Log.e(TAG, "Current provider does not support mode: " + mode
                    + ", setting to default mode");
            setMode(mDefaultMode);
        }

        // Reset internal states
        resetInternalState();

        // Update battery info
        updateBatteryInfo();

        // Update based on those values
        updateChargeControl();
    }

    @Override
    protected void onSettingsChanged(Uri uri) {
        handleSettingChange();
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("ChargingControlController Configuration:");
        pw.println("  Enabled: " + isEnabled());
        pw.println("  Mode: " + getMode());
        pw.println("  Limit: " + getLimit());
        pw.println("  StartTime: " + getStartTime());
        pw.println("  TargetTime: " + getTargetTime());
        pw.println("  HeatPause: " + isHeatPauseEnabled());
        pw.println();
        pw.println("ChargingControlController State:");
        pw.println("  mIsMonitoring: " + mIsMonitoring);
        pw.println("  mBypassReasons: " + mBypassReasons);
        pw.println("  mBypassLevel: " + mBypassLevel);
        pw.println("  mHeatLevel: " + mHeatLevel);
        pw.println("  mBatteryTemp: " + mBatteryTemp);
        pw.println("  mBatteryPct: " + mBatteryPct);
        pw.println("  mIsPowerConnected: " + mIsPowerConnected);
        pw.println("  mIsPlugged: " + mIsPlugged);
        pw.println("  mIsNotificationPosted: " + mChargingNotification.isPosted());
        pw.println("  mIsDoneNotification: " + mChargingNotification.isDoneNotification());
        pw.println("  mIsControlCancelledOnce: " + mIsControlCancelledOnce);
        pw.println();
        if (mCurrentProvider != null) {
            mCurrentProvider.dump(pw);
        }
    }

    /* Battery Broadcast Receiver */
    private class LineageHealthBatteryBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateBatteryInfo(intent);
            updateChargeControl();
        }
    }

    /* A representation of start and target time */
    static final class ChargeTime {
        private final long mStartTime;
        private final long mTargetTime;

        ChargeTime(long startTime, long targetTime) {
            mStartTime = startTime;
            mTargetTime = targetTime;
        }

        public long getStartTime() {
            return mStartTime;
        }

        public long getTargetTime() {
            return mTargetTime;
        }
    }
}
