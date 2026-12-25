/*
 * Copyright (C) 2026 Lunaris CLO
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

package com.android.wm.shell.splitscreen;

import static android.app.ActivityTaskManager.INVALID_TASK_ID;
import static android.view.Display.DEFAULT_DISPLAY;

import static com.android.wm.shell.common.split.SplitScreenUtils.isValidToSplit;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_INDEX_UNDEFINED;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_BOTTOM_OR_RIGHT;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT;
import static com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_UNDEFINED;
import static com.android.wm.shell.splitscreen.SplitScreen.STAGE_TYPE_UNDEFINED;

import android.app.ActivityManager.RunningTaskInfo;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;
import android.util.Pair;
import android.view.Choreographer;
import android.view.SurfaceControl;

import androidx.annotation.Nullable;

import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.common.ShellExecutor;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drives a live jelly/water-spring surface preview of the currently visible fullscreen app
 * while the user drags an app icon out of the system Sidebar to enter split screen.
 */
public class SidebarSplitDragController extends ISidebarSplitController.Stub {

    private static final String TAG = "SidebarSplitDragCtrl";

    private static final float EDGE_MARGIN_DP = 12f;
    private static final float SPLIT_GAP_DP = 12f;
    private static final float CORNER_RADIUS_DP = 26f;
    private static final float SHADOW_RADIUS_DP = 18f;

    // Underdamped spring constants for fluid jelly/water motion.
    private static final float SPRING_OMEGA = 20.5f;
    private static final float SPRING_ZETA = 0.64f;
    private static final float LEAD_OMEGA_SCALE = 1.16f;
    private static final float TRAIL_OMEGA_SCALE = 0.86f;

    // Water ripple wobble parameters kicked on half switches.
    private static final float WOBBLE_INITIAL_AMP = 0.032f;
    private static final float WOBBLE_DECAY_RATE = 6.5f;
    private static final float WOBBLE_ANGULAR_FREQ = 28.0f;

    private static final long COMMIT_RESET_FALLBACK_MS = 400L;

    private final Context mContext;
    private final SplitScreenController mSplitScreenController;
    private final ShellTaskOrganizer mTaskOrganizer;
    private final DisplayController mDisplayController;
    private final ShellExecutor mMainExecutor;

    private final SurfaceControl.Transaction mTmpTx = new SurfaceControl.Transaction();
    private final Rect mStableBounds = new Rect();

    @Nullable
    private Choreographer mChoreographer;
    @Nullable
    private SurfaceControl mPreviewLeash;
    private int mPreviewTaskId = INVALID_TASK_ID;
    private boolean mSessionActive;
    private boolean mAwaitingSplitCommit;
    private int mDropPosition = SPLIT_POSITION_UNDEFINED;

    // Display geometry captured at drag start.
    private int mDisplayWidth;
    private int mDisplayHeight;
    private float mDensity = 1f;
    private boolean mIsLandscape;

    // Animated card bounds & corner radius (in screen px) with velocities.
    private float mCurL, mCurT, mCurR, mCurB, mCurCorner;
    private float mVelL, mVelT, mVelR, mVelB, mVelCorner;
    private float mTargetL, mTargetT, mTargetR, mTargetB, mTargetCorner;

    // Elastic water wobble state.
    private float mWobbleAmp;
    private float mWobblePhase;
    private long mLastFrameNanos;
    private boolean mAnimating;

    @Nullable
    private IBinder mClientToken;

    private final IBinder.DeathRecipient mClientDeathRecipient;

    private final Runnable mCommitFallbackRunnable = () -> {
        if (mAwaitingSplitCommit) {
            mAwaitingSplitCommit = false;
            cancelDragPreviewInternal();
        }
    };

    private final SplitScreen.SplitScreenListener mSplitScreenListener =
            new SplitScreen.SplitScreenListener() {
                @Override
                public void onTaskStageChanged(int taskId, int stage, boolean visible) {
                    if (mAwaitingSplitCommit
                            && taskId == mPreviewTaskId
                            && stage != STAGE_TYPE_UNDEFINED) {
                        finishCommitHandoff();
                    }
                }

                @Override
                public void onSplitVisibilityChanged(boolean visible) {
                    if (mAwaitingSplitCommit && visible) {
                        finishCommitHandoff();
                    }
                }
            };

    private final Choreographer.FrameCallback mFrameCallback = this::onFrame;

    public SidebarSplitDragController(
            Context context,
            SplitScreenController splitScreenController,
            ShellTaskOrganizer taskOrganizer,
            DisplayController displayController,
            ShellExecutor mainExecutor) {
        mContext = context;
        mSplitScreenController = splitScreenController;
        mTaskOrganizer = taskOrganizer;
        mDisplayController = displayController;
        mMainExecutor = mainExecutor;
        mClientDeathRecipient = () ->
                mMainExecutor.execute(this::cancelDragPreviewInternal);
        mSplitScreenController.registerSplitScreenListener(mSplitScreenListener);
    }

    @Override
    public boolean beginDragPreview(IBinder clientToken) {
        final AtomicBoolean allowed = new AtomicBoolean(false);
        try {
            mMainExecutor.executeBlocking(() -> {
                allowed.set(beginDragPreviewInternal(clientToken));
            }, 1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "beginDragPreview interrupted", e);
        }
        return allowed.get();
    }

    @Override
    public void updateDragTarget(int dropPosition) {
        mMainExecutor.execute(() -> updateDragTargetInternal(dropPosition));
    }

    @Override
    public void commitDrop(PendingIntent intent, int userId, @Nullable Intent fillInIntent,
            int dropPosition) {
        mMainExecutor.execute(() -> commitDropInternal(intent, userId, fillInIntent, dropPosition));
    }

    @Override
    public void cancelDragPreview() {
        mMainExecutor.execute(this::cancelDragPreviewInternal);
    }

    private boolean beginDragPreviewInternal(@Nullable IBinder clientToken) {
        mMainExecutor.removeCallbacks(mCommitFallbackRunnable);
        mAwaitingSplitCommit = false;
        resetLeashImmediate();
        unlinkClientToken();

        if (!mSplitScreenController.isSplitScreenReady()) {
            return false;
        }

        if (mSplitScreenController.isSplitScreenVisible()) {
            // Already in split screen: allow dropping into either half without transforming
            // a fullscreen leash.
            linkClientToken(clientToken);
            mSessionActive = true;
            mDropPosition = SPLIT_POSITION_UNDEFINED;
            return true;
        }

        final Pair<RunningTaskInfo, SurfaceControl> top =
                mTaskOrganizer.getTopFullscreenStandardTask(DEFAULT_DISPLAY);
        if (top == null || !isValidToSplit(top.first)) {
            return false;
        }

        final DisplayLayout layout = mDisplayController.getDisplayLayout(DEFAULT_DISPLAY);
        if (layout == null || layout.width() <= 0 || layout.height() <= 0) {
            return false;
        }

        mDisplayWidth = layout.width();
        mDisplayHeight = layout.height();
        mIsLandscape = mDisplayWidth > mDisplayHeight;
        layout.getStableBounds(mStableBounds);
        if (mStableBounds.isEmpty()) {
            mStableBounds.set(0, 0, mDisplayWidth, mDisplayHeight);
        }
        mDensity = mContext.getResources().getDisplayMetrics().density;

        mPreviewTaskId = top.first.taskId;
        mPreviewLeash = top.second;
        mSessionActive = true;
        mDropPosition = SPLIT_POSITION_UNDEFINED;

        mCurL = 0f;
        mCurT = 0f;
        mCurR = mDisplayWidth;
        mCurB = mDisplayHeight;
        mCurCorner = 0f;
        mVelL = mVelT = mVelR = mVelB = mVelCorner = 0f;
        mTargetL = 0f;
        mTargetT = 0f;
        mTargetR = mDisplayWidth;
        mTargetB = mDisplayHeight;
        mTargetCorner = 0f;
        mWobbleAmp = 0f;
        mWobblePhase = 0f;

        linkClientToken(clientToken);
        return true;
    }

    private void updateDragTargetInternal(int dropPosition) {
        if (!mSessionActive || mAwaitingSplitCommit) {
            return;
        }
        if (dropPosition != SPLIT_POSITION_TOP_OR_LEFT
                && dropPosition != SPLIT_POSITION_BOTTOM_OR_RIGHT) {
            dropPosition = SPLIT_POSITION_UNDEFINED;
        }
        if (dropPosition == mDropPosition) {
            return;
        }
        final int prevPos = mDropPosition;
        mDropPosition = dropPosition;

        if (mPreviewLeash == null || !mPreviewLeash.isValid()) {
            return;
        }

        computeTargetRectForPosition(dropPosition);

        // Kick a water/jelly harmonic ripple whenever entering a half or switching halves.
        if (dropPosition != SPLIT_POSITION_UNDEFINED) {
            mWobbleAmp = (prevPos != SPLIT_POSITION_UNDEFINED)
                    ? WOBBLE_INITIAL_AMP * 1.15f
                    : WOBBLE_INITIAL_AMP;
            mWobblePhase = 0f;
        } else {
            mWobbleAmp = WOBBLE_INITIAL_AMP * 0.6f;
            mWobblePhase = 0f;
        }

        startAnimationLoop();
    }

    private void commitDropInternal(@Nullable PendingIntent intent, int userId,
            @Nullable Intent fillInIntent, int dropPosition) {
        if (!mSessionActive) {
            return;
        }
        if (intent == null
                || (dropPosition != SPLIT_POSITION_TOP_OR_LEFT
                        && dropPosition != SPLIT_POSITION_BOTTOM_OR_RIGHT)) {
            cancelDragPreviewInternal();
            return;
        }

        mDropPosition = dropPosition;
        if (mPreviewLeash != null && mPreviewLeash.isValid()) {
            // Park cleanly in the target half while WM prepares the real split transition.
            computeTargetRectForPosition(dropPosition);
            mWobbleAmp *= 0.25f;
            mAwaitingSplitCommit = true;
            startAnimationLoop();
            mMainExecutor.removeCallbacks(mCommitFallbackRunnable);
            mMainExecutor.executeDelayed(mCommitFallbackRunnable, COMMIT_RESET_FALLBACK_MS);
        } else {
            mSessionActive = false;
            unlinkClientToken();
        }

        mSplitScreenController.startIntent(
                intent,
                userId,
                fillInIntent,
                dropPosition,
                null /* options */,
                null /* hideTaskToken */,
                SPLIT_INDEX_UNDEFINED);
    }

    private void cancelDragPreviewInternal() {
        mMainExecutor.removeCallbacks(mCommitFallbackRunnable);
        mAwaitingSplitCommit = false;
        if (!mSessionActive) {
            resetLeashImmediate();
            unlinkClientToken();
            return;
        }

        mDropPosition = SPLIT_POSITION_UNDEFINED;
        if (mPreviewLeash != null && mPreviewLeash.isValid()) {
            computeTargetRectForPosition(SPLIT_POSITION_UNDEFINED);
            mWobbleAmp = WOBBLE_INITIAL_AMP * 0.5f;
            mWobblePhase = 0f;
            startAnimationLoop();
        } else {
            mSessionActive = false;
            unlinkClientToken();
        }
    }

    private void finishCommitHandoff() {
        mMainExecutor.removeCallbacks(mCommitFallbackRunnable);
        mAwaitingSplitCommit = false;
        mSessionActive = false;
        mDropPosition = SPLIT_POSITION_UNDEFINED;
        stopAnimationLoop();
        resetLeashImmediate();
        unlinkClientToken();
    }

    private void computeTargetRectForPosition(int dropPosition) {
        if (dropPosition == SPLIT_POSITION_UNDEFINED) {
            mTargetL = 0f;
            mTargetT = 0f;
            mTargetR = mDisplayWidth;
            mTargetB = mDisplayHeight;
            mTargetCorner = 0f;
            return;
        }

        final float margin = EDGE_MARGIN_DP * mDensity;
        final float halfGap = (SPLIT_GAP_DP * mDensity) * 0.5f;
        mTargetCorner = CORNER_RADIUS_DP * mDensity;

        if (!mIsLandscape) {
            final float midY = (mStableBounds.top + mStableBounds.bottom) * 0.5f;
            mTargetL = margin;
            mTargetR = mDisplayWidth - margin;
            if (dropPosition == SPLIT_POSITION_BOTTOM_OR_RIGHT) {
                // Dragged app goes to bottom -> existing app glides UP to top half.
                mTargetT = mStableBounds.top + margin * 0.5f;
                mTargetB = midY - halfGap;
            } else {
                // Dragged app goes to top -> existing app glides DOWN to bottom half.
                mTargetT = midY + halfGap;
                mTargetB = mStableBounds.bottom - margin * 0.5f;
            }
        } else {
            final float midX = (mStableBounds.left + mStableBounds.right) * 0.5f;
            mTargetT = margin;
            mTargetB = mDisplayHeight - margin;
            if (dropPosition == SPLIT_POSITION_BOTTOM_OR_RIGHT) {
                // Dragged app goes to right -> existing app glides LEFT to left half.
                mTargetL = mStableBounds.left + margin * 0.5f;
                mTargetR = midX - halfGap;
            } else {
                // Dragged app goes to left -> existing app glides RIGHT to right half.
                mTargetL = midX + halfGap;
                mTargetR = mStableBounds.right - margin * 0.5f;
            }
        }
    }

    private void startAnimationLoop() {
        if (mAnimating) {
            return;
        }
        if (mChoreographer == null) {
            mChoreographer = Choreographer.getInstance();
        }
        mAnimating = true;
        mLastFrameNanos = 0L;
        mChoreographer.postFrameCallback(mFrameCallback);
    }

    private void stopAnimationLoop() {
        if (!mAnimating) {
            return;
        }
        mAnimating = false;
        if (mChoreographer != null) {
            mChoreographer.removeFrameCallback(mFrameCallback);
        }
    }

    private void onFrame(long frameTimeNanos) {
        if (!mAnimating) {
            return;
        }
        if (mPreviewLeash == null || !mPreviewLeash.isValid()) {
            stopAnimationLoop();
            mPreviewLeash = null;
            mPreviewTaskId = INVALID_TASK_ID;
            mSessionActive = false;
            unlinkClientToken();
            return;
        }

        float dt = (mLastFrameNanos == 0L)
                ? (1f / 120f)
                : (frameTimeNanos - mLastFrameNanos) * 1e-9f;
        mLastFrameNanos = frameTimeNanos;
        dt = Math.max(0.004f, Math.min(dt, 0.033f));

        // Differential leading/trailing edge stiffness for natural jelly stretch in travel axis.
        float omegaL = SPRING_OMEGA;
        float omegaR = SPRING_OMEGA;
        float omegaT = SPRING_OMEGA;
        float omegaB = SPRING_OMEGA;

        if (!mIsLandscape) {
            final float curCy = (mCurT + mCurB) * 0.5f;
            final float tgtCy = (mTargetT + mTargetB) * 0.5f;
            if (tgtCy > curCy + 4f) {
                omegaB = SPRING_OMEGA * LEAD_OMEGA_SCALE;
                omegaT = SPRING_OMEGA * TRAIL_OMEGA_SCALE;
            } else if (tgtCy < curCy - 4f) {
                omegaT = SPRING_OMEGA * LEAD_OMEGA_SCALE;
                omegaB = SPRING_OMEGA * TRAIL_OMEGA_SCALE;
            }
        } else {
            final float curCx = (mCurL + mCurR) * 0.5f;
            final float tgtCx = (mTargetL + mTargetR) * 0.5f;
            if (tgtCx > curCx + 4f) {
                omegaR = SPRING_OMEGA * LEAD_OMEGA_SCALE;
                omegaL = SPRING_OMEGA * TRAIL_OMEGA_SCALE;
            } else if (tgtCx < curCx - 4f) {
                omegaL = SPRING_OMEGA * LEAD_OMEGA_SCALE;
                omegaR = SPRING_OMEGA * TRAIL_OMEGA_SCALE;
            }
        }

        // Two half-steps per frame for numerical stability across 60-120+ Hz refresh rates.
        final float subDt = dt * 0.5f;
        for (int s = 0; s < 2; s++) {
            mVelL = stepSpringVel(mCurL, mTargetL, mVelL, omegaL, SPRING_ZETA, subDt);
            mCurL += mVelL * subDt;

            mVelT = stepSpringVel(mCurT, mTargetT, mVelT, omegaT, SPRING_ZETA, subDt);
            mCurT += mVelT * subDt;

            mVelR = stepSpringVel(mCurR, mTargetR, mVelR, omegaR, SPRING_ZETA, subDt);
            mCurR += mVelR * subDt;

            mVelB = stepSpringVel(mCurB, mTargetB, mVelB, omegaB, SPRING_ZETA, subDt);
            mCurB += mVelB * subDt;

            mVelCorner = stepSpringVel(
                    mCurCorner, mTargetCorner, mVelCorner, SPRING_OMEGA, 0.78f, subDt);
            mCurCorner += mVelCorner * subDt;
        }

        if (mWobbleAmp > 0.0005f) {
            mWobbleAmp *= (float) Math.exp(-WOBBLE_DECAY_RATE * dt);
            mWobblePhase += WOBBLE_ANGULAR_FREQ * dt;
        } else {
            mWobbleAmp = 0f;
        }

        applyPreviewTransform();

        final boolean settled = isSettled(mCurL, mTargetL, mVelL)
                && isSettled(mCurT, mTargetT, mVelT)
                && isSettled(mCurR, mTargetR, mVelR)
                && isSettled(mCurB, mTargetB, mVelB)
                && isSettled(mCurCorner, mTargetCorner, mVelCorner)
                && mWobbleAmp < 0.0008f;

        if (settled) {
            mCurL = mTargetL;
            mCurT = mTargetT;
            mCurR = mTargetR;
            mCurB = mTargetB;
            mCurCorner = mTargetCorner;
            mVelL = mVelT = mVelR = mVelB = mVelCorner = 0f;
            mWobbleAmp = 0f;
            stopAnimationLoop();

            if (mDropPosition == SPLIT_POSITION_UNDEFINED && !mAwaitingSplitCommit) {
                resetLeashImmediate();
                mSessionActive = false;
                unlinkClientToken();
            } else {
                applyPreviewTransform();
            }
        } else if (mChoreographer != null) {
            mChoreographer.postFrameCallback(mFrameCallback);
        }
    }

    private void applyPreviewTransform() {
        final SurfaceControl leash = mPreviewLeash;
        if (leash == null || !leash.isValid() || mDisplayWidth <= 0 || mDisplayHeight <= 0) {
            return;
        }

        final float curW = Math.max(64f, mCurR - mCurL);
        final float curH = Math.max(64f, mCurB - mCurT);
        final float curCx = (mCurL + mCurR) * 0.5f;
        final float curCy = (mCurT + mCurB) * 0.5f;

        final float axisVel = mIsLandscape
                ? Math.abs((mVelL + mVelR) * 0.5f) / mDisplayWidth
                : Math.abs((mVelT + mVelB) * 0.5f) / mDisplayHeight;
        final float velStretch = Math.min(0.045f, axisVel * 0.038f);
        final float wobble = mWobbleAmp * (float) Math.sin(mWobblePhase);
        final float stretch = Math.max(-0.042f, Math.min(0.055f, velStretch + wobble));

        final float baseScale;
        final float scaleX;
        final float scaleY;
        if (!mIsLandscape) {
            baseScale = Math.max(0.25f, curW / mDisplayWidth);
            scaleY = baseScale * (1f + stretch);
            scaleX = baseScale / (1f + stretch * 0.65f);
        } else {
            baseScale = Math.max(0.25f, curH / mDisplayHeight);
            scaleX = baseScale * (1f + stretch);
            scaleY = baseScale / (1f + stretch * 0.65f);
        }

        final int cropW = Math.max(1, Math.min(mDisplayWidth, Math.round(curW / scaleX)));
        final int cropH = Math.max(1, Math.min(mDisplayHeight, Math.round(curH / scaleY)));

        final float visW = cropW * scaleX;
        final float visH = cropH * scaleY;
        final float posX = curCx - visW * 0.5f;
        final float posY = curCy - visH * 0.5f;

        final float cornerPx = Math.max(0f, mCurCorner);
        final float localCorner = cornerPx / Math.max(0.5f, baseScale);
        final float cornerFrac = Math.min(1f, cornerPx / Math.max(1f, CORNER_RADIUS_DP * mDensity));
        final float shadowRadius = (SHADOW_RADIUS_DP * mDensity) * cornerFrac;

        mTmpTx.setMatrix(leash, scaleX, 0f, 0f, scaleY)
                .setPosition(leash, posX, posY)
                .setWindowCrop(leash, cropW, cropH)
                .setCornerRadius(leash, localCorner)
                .setShadowRadius(leash, shadowRadius)
                .apply();
    }

    private void resetLeashImmediate() {
        stopAnimationLoop();
        final SurfaceControl leash = mPreviewLeash;
        mPreviewLeash = null;
        mPreviewTaskId = INVALID_TASK_ID;
        if (leash != null && leash.isValid()) {
            mTmpTx.setMatrix(leash, 1f, 0f, 0f, 1f)
                    .setPosition(leash, 0f, 0f)
                    .setWindowCrop(leash, null)
                    .setCornerRadius(leash, 0f)
                    .setShadowRadius(leash, 0f)
                    .apply();
        }
    }

    private void linkClientToken(@Nullable IBinder token) {
        if (token == null) {
            return;
        }
        try {
            token.linkToDeath(mClientDeathRecipient, 0);
            mClientToken = token;
        } catch (RemoteException e) {
            Log.w(TAG, "Client token already dead", e);
        }
    }

    private void unlinkClientToken() {
        final IBinder token = mClientToken;
        mClientToken = null;
        if (token != null) {
            try {
                token.unlinkToDeath(mClientDeathRecipient, 0);
            } catch (Exception ignored) {
            }
        }
    }

    private static float stepSpringVel(float cur, float target, float vel,
            float omega, float zeta, float dt) {
        final float acc = (omega * omega) * (target - cur) - (2f * zeta * omega) * vel;
        return vel + acc * dt;
    }

    private static boolean isSettled(float cur, float target, float vel) {
        return Math.abs(cur - target) < 0.5f && Math.abs(vel) < 2.0f;
    }
}
