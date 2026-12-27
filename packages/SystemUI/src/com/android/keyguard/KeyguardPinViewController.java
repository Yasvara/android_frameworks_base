/*
 * Copyright (C) 2020 The Android Open Source Project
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

package com.android.keyguard;

import static com.android.systemui.flags.Flags.LOCKSCREEN_ENABLE_LANDSCAPE;

import android.content.res.ColorStateList;
import android.hardware.input.InputManager;
import android.os.CountDownTimer;
import android.os.SystemClock;
import android.text.TextUtils;
import android.uilatencystats.UiLatencyStatsManager;
import android.util.PluralsMessageFormatter;
import android.view.View;

import androidx.annotation.Nullable;

import com.android.internal.logging.UiEvent;
import com.android.internal.logging.UiEventLogger;
import com.android.internal.util.LatencyTracker;
import com.android.internal.widget.LockPatternUtils;
import com.android.keyguard.KeyguardSecurityModel.SecurityMode;
import com.android.keyguard.domain.interactor.KeyguardKeyboardInteractor;
import com.android.systemui.authentication.shared.model.AuthenticationMethodModel;
import com.android.systemui.bouncer.shared.model.BouncerMessageStrings;
import com.android.systemui.bouncer.shared.model.LockoutMessageModel;
import com.android.systemui.bouncer.ui.helper.BouncerHapticPlayer;
import com.android.systemui.classifier.FalsingCollector;
import com.android.systemui.flags.FeatureFlags;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.policy.DevicePostureController;
import com.android.systemui.user.domain.interactor.SelectedUserInteractor;
import com.android.systemui.util.wrapper.LockPatternCheckerWrapper;
import com.android.systemui.yasvara.skin.YasBouncerHost;
import com.android.systemui.yasvara.skin.YasPinBouncerBridge;

import android.provider.Settings;
import com.android.internal.yasvara.YasvaraSettings;

import java.time.Duration;
import java.util.Optional;

public class KeyguardPinViewController
        extends KeyguardPinBasedInputViewController<KeyguardPINView> {
    private final KeyguardUpdateMonitor mKeyguardUpdateMonitor;
    private final DevicePostureController mPostureController;
    private final DevicePostureController.Callback mPostureCallback = posture ->
            mView.onDevicePostureChanged(posture);
    private LockPatternUtils mLockPatternUtils;
    private final FeatureFlags mFeatureFlags;
    private static final int DEFAULT_PIN_LENGTH = 6;
    private static final int MIN_FAILED_PIN_ATTEMPTS = 5;
    private NumPadButton mBackspaceKey;
    private View mOkButton = mView.findViewById(R.id.key_enter);

    private long mPinLength;
    private final UiEventLogger mUiEventLogger;
    private final EmergencyButtonController mPinEmergencyButtonController;
    private final FalsingCollector mPinFalsingCollector;
    private final UserActivityNotifier mPinUserActivityNotifier;
    private final YasBouncerHost mYasBouncerHost;
    @Nullable private YasPinBouncerBridge mYasBouncerBridge;
    @Nullable private CountDownTimer mYasLockoutTimer;
    @Nullable private String mPendingYasPromptMessage;

    private boolean mDisabledAutoConfirmation;

    protected KeyguardPinViewController(KeyguardPINView view,
            KeyguardUpdateMonitor keyguardUpdateMonitor,
            SecurityMode securityMode, LockPatternUtils lockPatternUtils,
            KeyguardSecurityCallback keyguardSecurityCallback,
            KeyguardMessageAreaController.Factory messageAreaControllerFactory,
            LatencyTracker latencyTracker,
            EmergencyButtonController emergencyButtonController,
            FalsingCollector falsingCollector,
            DevicePostureController postureController, FeatureFlags featureFlags,
            SelectedUserInteractor selectedUserInteractor, UiEventLogger uiEventLogger,
            KeyguardKeyboardInteractor keyguardKeyboardInteractor,
            BouncerHapticPlayer bouncerHapticPlayer,
            UserActivityNotifier userActivityNotifier,
            InputManager inputManager,
            LockPatternCheckerWrapper lockPatternCheckerWrapper,
            Optional<UiLatencyStatsManager> uiLatencyStatsManager,
            YasBouncerHost yasBouncerHost
    ) {
        super(view, keyguardUpdateMonitor, securityMode, lockPatternUtils, keyguardSecurityCallback,
                messageAreaControllerFactory, latencyTracker,
                emergencyButtonController, falsingCollector, featureFlags, selectedUserInteractor,
                keyguardKeyboardInteractor, bouncerHapticPlayer, userActivityNotifier, inputManager,
                lockPatternCheckerWrapper, uiLatencyStatsManager
        );
        mKeyguardUpdateMonitor = keyguardUpdateMonitor;
        mPostureController = postureController;
        mLockPatternUtils = lockPatternUtils;
        mFeatureFlags = featureFlags;
        view.setIsLockScreenLandscapeEnabled(mFeatureFlags.isEnabled(LOCKSCREEN_ENABLE_LANDSCAPE));
        mBackspaceKey = view.findViewById(R.id.delete_button);
        mPinLength = mLockPatternUtils.getPinLength(selectedUserInteractor.getSelectedUserId());
        mUiEventLogger = uiEventLogger;
        mPinEmergencyButtonController = emergencyButtonController;
        mPinFalsingCollector = falsingCollector;
        mPinUserActivityNotifier = userActivityNotifier;
        mYasBouncerHost = yasBouncerHost;
    }

    @Override
    protected void onViewAttached() {
        super.onViewAttached();

        View cancelBtn = mView.findViewById(R.id.cancel_button);
        if (cancelBtn != null) {
            cancelBtn.setOnClickListener(view -> {
                getKeyguardSecurityCallback().reset();
                getKeyguardSecurityCallback().onCancelClicked();
            });
        }
        mPasswordEntry.setUserActivityListener(this::onUserInput);
        mView.onDevicePostureChanged(mPostureController.getDevicePosture());
        mPostureController.addCallback(mPostureCallback);
        mPasswordEntry.setUsePinShapes(true);
        updateAutoConfirmationState();
        mView.updatePinScrambling(
                Settings.System.getIntForUser(getContext().getContentResolver(),
                        YasvaraSettings.System.LOCKSCREEN_PIN_SCRAMBLE_LAYOUT, 0,
                        mSelectedUserInteractor.getSelectedUserId()) == 1);

        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.detach();
            mYasBouncerBridge = null;
        }
        int expectedLen = mPinLength > 0 ? (int) mPinLength : 0;
        boolean showConfirm = shouldShowYasConfirmButton();
        mYasBouncerBridge = mYasBouncerHost.attach(
                mView,
                expectedLen,
                showConfirm,
                new YasBouncerHost.HostCallbacks() {
                    @Override
                    public void onTouchDown() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (mPinUserActivityNotifier != null) {
                            mPinUserActivityNotifier.notifyUserActivity();
                        }
                    }

                    @Override
                    public void onDigit(char digit) {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (!mLockedOut) {
                            if (!mPasswordEntry.isEnabled() && mPendingLockCheck == null) {
                                mView.setPasswordEntryInputEnabled(true);
                            }
                            if (mPasswordEntry.isEnabled()) {
                                mPasswordEntry.append(digit);
                            }
                        }
                    }

                    @Override
                    public void onBackspace() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (mPasswordEntry.isEnabled() && !mLockedOut) {
                            mPasswordEntry.deleteLastChar();
                            updateYasBouncerState();
                        }
                    }

                    @Override
                    public void onClearAll() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (mPasswordEntry.isEnabled() && !mLockedOut
                                && mPasswordEntry.getText().length() > 0) {
                            mPasswordEntry.reset(true, true);
                            updateYasBouncerState();
                        }
                    }

                    @Override
                    public void onConfirm() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (!mLockedOut && mPasswordEntry.getText().length() > 0) {
                            verifyPasswordAndUnlock();
                        }
                    }

                    @Override
                    public void onEmergency() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        if (mPinEmergencyButtonController != null) {
                            mPinEmergencyButtonController.takeEmergencyCallAction();
                        } else {
                            View emergencyBtn = mView.findViewById(R.id.emergency_call_button);
                            if (emergencyBtn != null) {
                                emergencyBtn.performClick();
                            }
                        }
                    }

                    @Override
                    public void onCancel() {
                        if (mPinFalsingCollector != null) {
                            mPinFalsingCollector.avoidGesture();
                        }
                        getKeyguardSecurityCallback().reset();
                        getKeyguardSecurityCallback().onCancelClicked();
                    }
                });
        updateYasBouncerState();
        if (mPendingYasPromptMessage != null) {
            mYasBouncerBridge.updatePromptMessage(mPendingYasPromptMessage);
        }
    }

    protected void onUserInput() {
        super.onUserInput();
        int enteredLen = mPasswordEntry.getText().length();
        if (mYasBouncerBridge != null) {
            if (!mLockedOut && enteredLen > 0) {
                mPendingYasPromptMessage = null;
                mYasBouncerBridge.updatePromptMessage(null);
            }
            mYasBouncerBridge.updateEnteredLength(enteredLen);
        }
        if (isAutoPinConfirmEnabledInSettings()) {
            updateAutoConfirmationState();
            if (mPasswordEntry.getText().length() == mPinLength
                    && mOkButton.getVisibility() == View.INVISIBLE) {
                mUiEventLogger.log(PinBouncerUiEvent.ATTEMPT_UNLOCK_WITH_AUTO_CONFIRM_FEATURE);
                verifyPasswordAndUnlock();
            }
        }
        updateYasBouncerState();
    }

    @Override
    protected void onViewDetached() {
        super.onViewDetached();
        cancelYasLockoutTimer();
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.detach();
            mYasBouncerBridge = null;
        }
        mPostureController.removeCallback(mPostureCallback);
    }

    @Override
    public void onResume(int reason) {
        super.onResume(reason);
        updateYasBouncerState();
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.triggerAppearAnimation();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        cancelYasLockoutTimer();
    }

    @Override
    void resetState() {
        super.resetState();
        if (!mLockedOut) {
            cancelYasLockoutTimer();
            mPendingYasPromptMessage = null;
            if (mYasBouncerBridge != null) {
                mYasBouncerBridge.updatePromptMessage(null);
            }
        }
        updateAutoConfirmationState();
    }

    @Override
    protected void startErrorAnimation() {
        super.startErrorAnimation();
        updateAutoConfirmationState();
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.triggerErrorShake();
            mYasBouncerBridge.updateEnteredLength(0);
            if (!mLockedOut) {
                CharSequence areaMsg = mMessageAreaController != null
                        ? mMessageAreaController.getMessage() : null;
                String wrongMsg = !TextUtils.isEmpty(areaMsg)
                        ? areaMsg.toString()
                        : mView.getResources().getString(mView.getWrongPasswordStringId(false));
                mPendingYasPromptMessage = wrongMsg;
                mYasBouncerBridge.updatePromptMessage(wrongMsg);
            }
        }
    }

    @Override
    public void showMessage(CharSequence message, ColorStateList colorState, boolean animated) {
        super.showMessage(message, colorState, animated);
        String msg = !TextUtils.isEmpty(message) ? message.toString() : null;
        mPendingYasPromptMessage = msg;
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.updatePromptMessage(msg);
        }
    }

    @Override
    public void showPromptReason(int reason) {
        super.showPromptReason(reason);
        String msg = null;
        if (reason != PROMPT_REASON_NONE) {
            int promptReasonStringRes = mView.getPromptReasonStringRes(reason);
            if (promptReasonStringRes != 0) {
                msg = mView.getResources().getString(promptReasonStringRes);
            }
        }
        mPendingYasPromptMessage = msg;
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.updatePromptMessage(msg);
        }
    }

    @Override
    public void startAppearAnimation() {
        super.startAppearAnimation();
        if (mYasBouncerBridge != null) {
            mYasBouncerBridge.triggerAppearAnimation();
        }
        mView.updatePinScrambling(
                Settings.System.getIntForUser(getContext().getContentResolver(),
                        YasvaraSettings.System.LOCKSCREEN_PIN_SCRAMBLE_LAYOUT, 0,
                        mSelectedUserInteractor.getSelectedUserId()) == 1);
    }

    @Override
    public boolean startDisappearAnimation(Runnable finishRunnable) {
        return mView.startDisappearAnimation(
                mKeyguardUpdateMonitor.needsSlowUnlockTransition(), finishRunnable);
    }

    @Override
    protected void handleAttemptLockout(Duration lockoutEndTime) {
        super.handleAttemptLockout(lockoutEndTime);
        updateAutoConfirmationState();
        startYasLockoutTimer(lockoutEndTime);
    }

    private void startYasLockoutTimer(Duration lockoutEndTime) {
        cancelYasLockoutTimer();
        long now = SystemClock.elapsedRealtime();
        long secondsInFuture = (long) Math.ceil((lockoutEndTime.toMillis() - now) / 1000.0);
        if (secondsInFuture <= 0) {
            return;
        }
        mYasLockoutTimer = new CountDownTimer(secondsInFuture * 1000L, 1000L) {
            @Override
            public void onTick(long millisUntilFinished) {
                long secondsRemaining = Math.max(1L, Math.round(millisUntilFinished / 1000.0));
                LockoutMessageModel lockoutMessageModel =
                        BouncerMessageStrings.INSTANCE.primaryAuthLockedOut(
                                AuthenticationMethodModel.Pin.INSTANCE, secondsRemaining);
                String msg = PluralsMessageFormatter.format(
                        mView.getResources(),
                        lockoutMessageModel.primaryFormatterArgs(),
                        lockoutMessageModel.getPrimaryMessage());
                mPendingYasPromptMessage = msg;
                if (mYasBouncerBridge != null) {
                    mYasBouncerBridge.updatePromptMessage(msg);
                }
            }

            @Override
            public void onFinish() {
                mYasLockoutTimer = null;
                mPendingYasPromptMessage = null;
                if (mYasBouncerBridge != null) {
                    mYasBouncerBridge.updatePromptMessage(null);
                    updateYasBouncerState();
                }
            }
        }.start();
    }

    private void cancelYasLockoutTimer() {
        if (mYasLockoutTimer != null) {
            mYasLockoutTimer.cancel();
            mYasLockoutTimer = null;
        }
    }

    private boolean shouldShowYasConfirmButton() {
        return !(isAutoPinConfirmEnabledInSettings() && !mDisabledAutoConfirmation);
    }

    private void updateYasBouncerState() {
        if (mYasBouncerBridge == null) return;
        mYasBouncerBridge.updateEnteredLength(mPasswordEntry.getText().length());
        mYasBouncerBridge.updateShowConfirm(shouldShowYasConfirmButton());
    }

    private void updateAutoConfirmationState() {
        mDisabledAutoConfirmation = mLockPatternUtils.getCurrentFailedPasswordAttempts(
                mSelectedUserInteractor.getSelectedUserId()) >= MIN_FAILED_PIN_ATTEMPTS;
        updateOKButtonVisibility();
        updateBackSpaceVisibility();
        updatePinHinting();
        updateYasBouncerState();
    }

    /**
     * Updates the visibility of the OK button for auto confirm feature
     */
    private void updateOKButtonVisibility() {
        if (isAutoPinConfirmEnabledInSettings() && !mDisabledAutoConfirmation) {
            mOkButton.setVisibility(View.INVISIBLE);
        } else {
            mOkButton.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Updates the visibility and the enabled state of the backspace.
     * Visibility changes are only for auto confirmation configuration.
     */
    private void updateBackSpaceVisibility() {
        boolean isAutoConfirmation = isAutoPinConfirmEnabledInSettings();
        mBackspaceKey.setTransparentMode(/* isTransparentMode= */
                isAutoConfirmation && !mDisabledAutoConfirmation);
        if (isAutoConfirmation) {
            if (mPasswordEntry.getText().length() > 0
                    || mDisabledAutoConfirmation) {
                mBackspaceKey.setVisibility(View.VISIBLE);
            } else {
                mBackspaceKey.setVisibility(View.INVISIBLE);
            }
        }
    }
    /** Updates whether to use pin hinting or not. */
    void updatePinHinting() {
        mPasswordEntry.setIsPinHinting(isAutoPinConfirmEnabledInSettings() && isPinHinting()
                && !mDisabledAutoConfirmation);
    }

    /**
     * Responsible for identifying if PIN hinting is to be enabled or not
     */
    private boolean isPinHinting() {
        return mPinLength == DEFAULT_PIN_LENGTH;
    }

    /**
     * Responsible for identifying if auto confirm is enabled or not in Settings and
     * a valid PIN_LENGTH is stored on the device (though the latter check is only to make it more
     * robust since we only allow enabling PIN confirmation if the user has a valid PIN length
     * saved on device)
     */
    private boolean isAutoPinConfirmEnabledInSettings() {
        //Checks if user has enabled the auto confirm in Settings
        return mLockPatternUtils.isAutoPinConfirmEnabled(
                mSelectedUserInteractor.getSelectedUserId())
                && mPinLength != LockPatternUtils.PIN_LENGTH_UNAVAILABLE;
    }

    /** UI Events for the auto confirmation feature in*/
    enum PinBouncerUiEvent implements UiEventLogger.UiEventEnum {
        @UiEvent(doc = "Attempting to unlock the device with the auto confirm feature.")
        ATTEMPT_UNLOCK_WITH_AUTO_CONFIRM_FEATURE(1547);

        private final int mId;

        PinBouncerUiEvent(int id) {
            mId = id;
        }

        @Override
        public int getId() {
            return mId;
        }
    }
}
