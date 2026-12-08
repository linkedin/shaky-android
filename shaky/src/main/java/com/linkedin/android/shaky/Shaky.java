/**
 * Copyright (C) 2016 LinkedIn Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.linkedin.android.shaky;

import android.app.Activity;
import android.app.Application;
import android.app.DialogFragment;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.jraska.falcon.Falcon;
import com.squareup.seismic.ShakeDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Listens for a shake and then starts the feedback submission flow.
 * <p/>
 * Note: this class supports attaching and detaching activities for configuration changes, but if
 * the {@link CollectDataTask} completes while there is no activity attached, the feedback
 * flow will be terminated.
 */
public class Shaky implements ShakeDetector.Listener {

    private static final String TAG = "Shaky";
    private static final String SEND_FEEDBACK_TAG = "SendFeedback";
    private static final String COLLECT_DATA_TAG = "CollectFeedbackData";
    private static final String CUSTOM_DIALOG_TAG = "CustomDialog";

    private static final long SHAKE_COOLDOWN_MS = TimeUnit.SECONDS.toMillis(5);
    private final ShakeDelegate delegate;
    private final ShakeDetector shakeDetector;
    @Nullable
    private final ShakyFlowCallback shakyFlowCallback;

    private boolean isBottomSheetFlowActive = false;
    @Nullable
    private String feedbackTitle;

    @Nullable
    private Activity activity;
    private Context appContext;
    private long lastShakeTime;
    private CollectDataTask collectDataTask;
    private String actionThatStartedTheActivity;
    private FlowType flowType = FlowType.FEEDBACK_FLOW;

    Shaky(@NonNull Context context, @NonNull ShakeDelegate delegate, @Nullable ShakyFlowCallback callback) {
        appContext = context.getApplicationContext();
        this.delegate = delegate;
        this.shakyFlowCallback = callback;
        shakeDetector = new ShakeDetector(this);

        shakeDetector.setSensitivity(getDetectorSensitivityLevel());

        IntentFilter filter = new IntentFilter();
        filter.addAction(ActionConstants.ACTION_START_FEEDBACK_FLOW);
        filter.addAction(ActionConstants.ACTION_START_BUG_REPORT);
        filter.addAction(ActionConstants.ACTION_START_GENERAL_FEEDBACK);
        filter.addAction(ActionConstants.ACTION_DIALOG_DISMISSED_BY_USER);
        filter.addAction(FeedbackActivity.ACTION_END_FEEDBACK_FLOW);
        filter.addAction(FeedbackActivity.ACTION_ACTIVITY_CLOSED_BY_USER);
        filter.addAction(ShakySettingDialog.UPDATE_SHAKY_SENSITIVITY);
        LocalBroadcastManager.getInstance(appContext).registerReceiver(createReceiver(), filter);
    }

    /**
     * Entry point into this API.
     *
     * Registers shaky to the current application.
     */
    @NonNull
    public static Shaky with(@NonNull Application application, @NonNull ShakeDelegate delegate) {
        return with(application, delegate, null);
    }

    /**
     * Entry point into this API.
     *
     * Registers shaky to the current application.
     */
    @NonNull
    public static Shaky with(@NonNull Application application,
                             @NonNull ShakeDelegate delegate,
                             @Nullable ShakyFlowCallback callback) {
        Shaky shaky = new Shaky(application.getApplicationContext(), delegate, callback);
        LifecycleCallbacks lifecycleCallbacks = new LifecycleCallbacks(shaky);
        application.registerActivityLifecycleCallbacks(lifecycleCallbacks);
        return shaky;
    }

    /**
     * Start the shaky feedback flow manually.
     */
    public void startFeedbackFlow() {
        startFeedbackFlow(null);
    }

    /**
     * Start shaky manually for a custom flow.
     *
     * @param action the flow to start. If null, starts the feedback flow by default. Otherwise
     *               starts the custom flow (if valid).
     */
    public void startFeedbackFlow(@Nullable String action) {
        if (shakyFlowCallback != null) {
            shakyFlowCallback.onShakyStarted(ShakyFlowCallback.SHAKY_STARTED_MANUALLY);
        }
        if (!canStartFeedbackFlow()) {
            return;
        }
        if (action != null) {
            if (isValidStartAction(action)) {
                actionThatStartedTheActivity = action;
            }
        } else {
            actionThatStartedTheActivity = ActionConstants.ACTION_START_FEEDBACK_FLOW;
        }
        doStartFeedbackFlow();
    }

    /**
     * Start edit screenshot manually for a custom flow.
     *
     * @param screenshotUri the flow to start. If null, starts the feedback flow by default. Otherwise
     *               starts the custom flow (if valid).
     */
    public void startEditScreenshotFlow(@Nullable Uri screenshotUri) {
        if (screenshotUri != null) {
            actionThatStartedTheActivity = ActionConstants.ACTION_START_SCREENSHOT_EDIT_FLOW;
            flowType = FlowType.SCREENSHOT_EDIT_FLOW;
            Result result = new Result();
            result.setScreenshotUri(screenshotUri);
            startFeedbackActivity(result);
        } else {
            actionThatStartedTheActivity = ActionConstants.ACTION_START_FEEDBACK_FLOW;
            doStartFeedbackFlow();
        }
    }

    public void setSensitivity(@ShakeDelegate.SensitivityLevel int sensitivityLevel) {
        delegate.setSensitivityLevel(sensitivityLevel);
        shakeDetector.setSensitivity(getDetectorSensitivityLevel());
    }

    void setActivity(@Nullable Activity activity) {
        this.activity = activity;
        if (activity != null) {
            start();
            // we're attaching to a new Activity instance
            // make sure the UI is in sync with the AsyncTask state
            dismissCollectFeedbackDialogIfNecessary();
        } else {
            stop();
        }
    }

    private void doStartFeedbackFlow() {
        new CollectDataDialog().show(activity.getFragmentManager(), COLLECT_DATA_TAG);
        if (shakyFlowCallback != null) {
            shakyFlowCallback.onCollectingData();
        }
        collectDataTask = new CollectDataTask(activity, delegate, createCallback());
        getScreenshotBitmap();
    }

    /**
     * Start listening for shakes. Should be called when the {@link Activity} is resumed.
     */
    private void start() {
        if (!delegate.isEnabled()) {
            return;
        }

        shakeDetector.start((SensorManager) activity.getSystemService(Context.SENSOR_SERVICE), SensorManager.SENSOR_DELAY_NORMAL);
    }

    /**
     * Stop listening for shakes. Safe to call when already stopped. Should be called when the
     * {@link Activity} is paused.
     */
    private void stop() {
        shakeDetector.stop();
    }

    /**
     * Checks If the flow to start is a valid flow or not.
     * @param action the provided flow to start
     *
     * @return true if the flow is a valid flow.
     */
    private boolean isValidStartAction(String action) {
        return action.equals(ActionConstants.ACTION_START_FEEDBACK_FLOW)
                || action.equals(ActionConstants.ACTION_START_BUG_REPORT)
                || action.equals(ActionConstants.ACTION_START_GENERAL_FEEDBACK);
    }

    @Override
    public void hearShake() {
        if (!delegate.shouldHandleShake()) {
            Log.i(TAG, "Ignoring shake: delegate declined to handle it");
            return;
        }

        if(delegate.isCustomHandlingOfShakeEnabled()) {
            if (shakyFlowCallback != null) {
                shakyFlowCallback.onShakyStarted(ShakyFlowCallback.SHAKY_STARTED_BY_SHAKE);
            }

            if (shouldIgnoreShake() || !canStartFeedbackFlow() || activity==null) {
                return;
            }

            actionThatStartedTheActivity = ActionConstants.ACTION_START_FEEDBACK_FLOW;
            doStartFeedbackFlow();
        } else {
            launchShakeBottomSheet(ShakyFlowCallback.SHAKY_STARTED_BY_SHAKE);
        }
    }

    private void launchShakeBottomSheet(@ShakyFlowCallback.ShakyStartedReason int reason) {
        if (shakyFlowCallback != null) {
            shakyFlowCallback.onShakyStarted(reason);
        }

        if ((reason != ShakyFlowCallback.SHAKY_STARTED_MANUALLY && shouldIgnoreShake()) || !canStartFeedbackFlow()) {
            return;
        }

        if (delegate.shouldUseBottomSheet()) {
            if (activity != null) {
                BottomSheetDialog bottomSheetDialog;
                bottomSheetDialog = new BottomSheetDialog(activity, delegate.getBottomSheetTheme());
                isBottomSheetFlowActive = true;

                View sheetView = LayoutInflater.from(activity).inflate(R.layout.shaky_feedback_bottomsheet, null);

                RecyclerView recyclerView = sheetView.findViewById(R.id.shaky_recyclerView_bottomsheet);
                recyclerView.setLayoutManager(new LinearLayoutManager(activity));
                recyclerView.setAdapter(
                        new BottomSheetFeedbackTypeAdapter(
                                getData(activity),
                                bottomSheetDialog,
                                delegate.getBottomSheetTheme())
                );

                bottomSheetDialog.setContentView(sheetView);
                bottomSheetDialog.show();
            }
        } else {
            launchShakePopupDialog();
        }

        if (shakyFlowCallback != null) {
            shakyFlowCallback.onUserPromptShown();
        }
    }

    private void launchShakePopupDialog() {
        Bundle arguments = new Bundle();
        if (delegate.getDialogTitle() != null) {
            arguments.putString(SendFeedbackDialog.CUSTOM_TITLE, delegate.getDialogTitle());
        }
        if (delegate.getDialogMessage() != null) {
            arguments.putString(SendFeedbackDialog.CUSTOM_MESSAGE, delegate.getDialogMessage());
        }
        if (delegate.getPopupTheme() != null) {
            arguments.putInt(SendFeedbackDialog.THEME, delegate.getPopupTheme());
        }
        arguments.putBoolean(SendFeedbackDialog.SHOULD_DISPLAY_SETTING_UI, delegate.shouldShowSettingsUI());
        arguments.putInt(ShakySettingDialog.SHAKY_CURRENT_SENSITIVITY, delegate.getSensitivityLevel());
        if (delegate.getCustomDialog() != null) {
            DialogFragment customDialog = delegate.getCustomDialog();
            if (delegate.getCustomDialog() instanceof SendFeedbackDialog) {
                customDialog.setArguments(arguments);
            }
            customDialog.show(activity.getFragmentManager(), CUSTOM_DIALOG_TAG);
        } else {
            SendFeedbackDialog sendFeedbackDialog = new SendFeedbackDialog();
            sendFeedbackDialog.setArguments(arguments);
            sendFeedbackDialog.show(activity.getFragmentManager(), SEND_FEEDBACK_TAG);
        }
    }

    @NonNull
    private BottomSheetFeedbackItem[] getData(@NonNull Activity activity) {
        return new BottomSheetFeedbackItem[]{
                new BottomSheetFeedbackItem(
                        activity.getString(R.string.shaky_row1_title),
                        activity.getString(R.string.shaky_row1_subtitle),
                        R.drawable.shaky_img_magnifying_glass_56dp,
                        BottomSheetFeedbackItem.BUG,
                        ActionConstants.ACTION_START_BUG_REPORT
                ),
                new BottomSheetFeedbackItem(
                        activity.getString(R.string.shaky_row3_title),
                        activity.getString(R.string.shaky_row3_subtitle),
                        R.drawable.shaky_img_message_bubbles_56dp,
                        BottomSheetFeedbackItem.GENERAL,
                        ActionConstants.ACTION_START_GENERAL_FEEDBACK
                ),
                new BottomSheetFeedbackItem(
                        activity.getString(R.string.shaky_dismiss_title),
                        activity.getString(R.string.shaky_dismiss_subtitle),
                        R.drawable.shaky_dismiss,
                        BottomSheetFeedbackItem.DISMISS,
                        ActionConstants.ACTION_DISMISS
                ),
        };
    }

    /**
     * @return true if a shake happened in the last {@link #SHAKE_COOLDOWN_MS}, false otherwise.
     */
    @VisibleForTesting
    boolean shouldIgnoreShake() {
        long now = System.currentTimeMillis();
        if (now < lastShakeTime + SHAKE_COOLDOWN_MS) {
            if (shakyFlowCallback != null) {
                shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_TOO_FREQUENT);
            }
            return true;
        }
        lastShakeTime = now;
        return false;
    }

    /**
     * @return true if we're not currently in a feedback flow, false otherwise.
     */
    @VisibleForTesting
    boolean canStartFeedbackFlow() {
        if (activity == null) {
            if (shakyFlowCallback != null) {
                shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_NO_RESUMED_ACTIVITY);
            }
            return false;
        }
        boolean canStart = !(activity instanceof FeedbackActivity)
                && activity.getFragmentManager().findFragmentByTag(SEND_FEEDBACK_TAG) == null
                && activity.getFragmentManager().findFragmentByTag(COLLECT_DATA_TAG) == null;
        if (!canStart && shakyFlowCallback != null) {
            shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_ALREADY_STARTED);
        }
        return canStart;
    }

    /**
     * Captures screenshot(s) as a Bitmap. This method implements a multi-step approach to capture
     * screenshots:
     * 1. `Falcon` - Fast single-bitmap capture of the entire screen (Canvas-based). However, fails
     * if UI contains hardware bitmaps.
     * 2. If {@link ShakeDelegate#enableMultiWindowCapture()} is enabled:
     *    - `PixelCopy` multi-window - Captures each window separately to handle hardware bitmaps.
     *    - Falls back to {@link Utils#capture} if PixelCopy fails.
     * 3. If multi-window capture is disabled (default):
     *    - {@link Utils#capture} fallback - Main activity only.
     */
    private void getScreenshotBitmap() {
        try {
            Bitmap bitmap = Falcon.takeScreenshotBitmap(activity);
            if (bitmap != null) {
                collectDataTask.execute(bitmap);
                return;
            }
        } catch (Exception exception) {
            Log.e(TAG, "Falcon failed: " + exception.getMessage() + ", falling back");
        }

        // Falcon failed - check if multi-window capture is enabled
        if (delegate.enableMultiWindowCapture()) {
            // Use PixelCopy to capture all windows separately
            MultiWindowScreenshotCapture.captureMultipleAsync(activity, (List<Bitmap> bitmaps) -> {
                if (bitmaps != null && !bitmaps.isEmpty()) {
                    Log.i(TAG, "PixelCopy captured " + bitmaps.size() + " screenshot(s)");
                    // Convert List to array for CollectDataTask
                    Bitmap[] bitmapArray = bitmaps.toArray(new Bitmap[0]);
                    // Pass the captured bitmaps as params to CollectDataTask
                    collectDataTask.execute(bitmapArray);
                } else {
                    // PixelCopy failed - try final fallback
                    Log.e(TAG, "PixelCopy failed, falling back to Canvas");
                    captureWithCanvas();
                }
            });
        } else {
            // Multi-window capture disabled - use single-screenshot fallback
            captureWithCanvas();
        }
    }

    /**
     * Final fallback when all other screenshot methods fail.
     * Attempts to capture at least the main window via {@link Utils#capture}.
     */
    private void captureWithCanvas() {
        final CollectDataTask task = collectDataTask;
        if (task == null) {
            return;
        }
        // This can run after the activity was detached, so read the field only once.
        final Activity currentActivity = activity;
        if (currentActivity == null || currentActivity.isFinishing()) {
            Log.e(TAG, "Screenshot capture failed, no activity to capture");
            Bitmap noScreenshot = null;
            task.execute(noScreenshot);
            return;
        }
        Window window = currentActivity.getWindow();
        Utils.captureAsync(window.getDecorView().getRootView(), window, (Bitmap bitmap) -> {
            if (bitmap == null) {
                Log.e(TAG, "Screenshot capture failed");
            }
            // Execute task regardless - user can still submit feedback without screenshot
            task.execute(bitmap);
        });
    }

    private void dismissCollectFeedbackDialogIfNecessary() {
        if (collectDataTask != null || activity == null) {
            return;
        }

        CollectDataDialog dialog = (CollectDataDialog) activity.getFragmentManager()
                                                               .findFragmentByTag(COLLECT_DATA_TAG);

        if (dialog != null) {
            dialog.dismiss();
        }
    }

    /**
     * Receiver for start and end of feedback flow. When the user accepts the
     * dialog, starts the collect data background task.
     */
    @NonNull
    private BroadcastReceiver createReceiver() {
        return new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (ActionConstants.ACTION_START_FEEDBACK_FLOW.equals(intent.getAction())
                        || ActionConstants.ACTION_START_BUG_REPORT.equals(intent.getAction())
                        || ActionConstants.ACTION_START_GENERAL_FEEDBACK.equals(intent.getAction())) {
                    if (activity != null) {
                        actionThatStartedTheActivity = intent.getAction();
                        if (isBottomSheetFlowActive) {
                            feedbackTitle = intent.getStringExtra(
                                    BottomSheetFeedbackTypeAdapter.EXTRA_FEEDBACK_TITLE
                            );
                        }
                        doStartFeedbackFlow();
                    }
                } else if (ActionConstants.ACTION_DIALOG_DISMISSED_BY_USER.equals(intent.getAction())
                        || FeedbackActivity.ACTION_ACTIVITY_CLOSED_BY_USER.equals(intent.getAction())) {
                    if (shakyFlowCallback != null) {
                        shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_BY_USER);
                    }
                } else if (FeedbackActivity.ACTION_END_FEEDBACK_FLOW.equals(intent.getAction())) {
                    if (activity != null) {
                        delegate.submit(activity, unpackResult(intent));
                    }
                    if (shakyFlowCallback != null) {
                        shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_SUBMITTED);
                    }
                } else if (ShakySettingDialog.UPDATE_SHAKY_SENSITIVITY.equals(intent.getAction())) {
                    setSensitivity(intent.getIntExtra(ShakySettingDialog.SHAKY_NEW_SENSITIVITY, ShakeDelegate.SENSITIVITY_MEDIUM));
                    if (shakyFlowCallback != null) {
                        shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_SENSITIVITY_UPDATED);
                    }
                } else if (FeedbackActivity.ACTION_COMPLETE_EDIT_SCREENSHOT.equals(intent.getAction())) {
                    if (activity != null) {
                        Result result = new Result(new Bundle());
                        result.setScreenshotUri(intent.getParcelableExtra(FeedbackActivity.SCREENSHOT_URI));
                        delegate.submitScreenshot(activity, result);
                    }
                    if (shakyFlowCallback != null) {
                        shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_SUBMITTED);
                    }
                }
            }
        };
    }

    /**
     * Callback for after the background task finishes gathering information.
     */
    @NonNull
    private CollectDataTask.Callback createCallback() {
        return new CollectDataTask.Callback() {
            @Override
            public void onDataReady(@Nullable Result result) {
                boolean shouldStartFeedbackActivity = activity != null && collectDataTask != null;
                collectDataTask = null;
                dismissCollectFeedbackDialogIfNecessary();
                Result safeResult = result != null ? result : new Result();

                // Handle custom shake flow
                if (delegate.isCustomHandlingOfShakeEnabled()) {
                    if (activity != null) {
                        delegate.performCustomActionOnShake(activity, safeResult);
                    }

                    if (shakyFlowCallback != null) {
                        shakyFlowCallback.onShakyStarted(ShakyFlowCallback.SHAKY_STARTED_BY_SHAKE);
                    }
                    return;
                }

                if (shouldStartFeedbackActivity && !isBottomSheetFlowActive) {
                    startFeedbackActivity(safeResult);
                    return;
                } else {
                    if (activity != null) {
                       safeResult.setTitle(feedbackTitle);

                        // add file provider data to all attachments
                        ArrayList<Uri> secureAttachments = new ArrayList<>();
                        for (Uri attachment : safeResult.getAttachments()) {
                            secureAttachments.add(Utils.getProviderUri(appContext, attachment));
                        }
                        safeResult.setAttachments(secureAttachments);
                        delegate.submit(activity, safeResult);
                        // reset the value to avoid any inconsistent behaviour
                        isBottomSheetFlowActive = false;
                        return;
                    }
                }

                if (shakyFlowCallback != null) {
                    shakyFlowCallback.onShakyFinished(ShakyFlowCallback.SHAKY_FINISHED_NO_RESUMED_ACTIVITY);
                }
            }
        };
    }

    /**
     * Launches the main feedback activity with the bundle extra data.
     */
    private void startFeedbackActivity(@NonNull Result result) {
        Intent intent = FeedbackActivity.newIntent(activity,
                result.getScreenshotUri(),
                result.getData(),
                delegate.resMenu,
                actionThatStartedTheActivity,
                delegate.getTheme() != null ? delegate.getTheme() : FeedbackActivity.MISSING_RESOURCE,
                flowType);
        activity.startActivity(intent);

        if (shakyFlowCallback != null) {
            shakyFlowCallback.onConfiguringFeedback();
        }
    }

    private Result unpackResult(Intent intent) {
        Result result = new Result(intent.getBundleExtra(FeedbackActivity.USER_DATA));
        result.setScreenshotUri((Uri) intent.getParcelableExtra(FeedbackActivity.SCREENSHOT_URI));
        result.setTitle(intent.getStringExtra(FeedbackActivity.TITLE));
        result.setMessage(intent.getStringExtra(FeedbackActivity.MESSAGE));
        result.setSubcategory(intent.getStringExtra(FeedbackActivity.SUBCATEGORY));

        // add file provider data to all attachments
        ArrayList<Uri> fileProviderAttachments = new ArrayList<>();
        for (Uri attachment : result.getAttachments()) {
            fileProviderAttachments.add(Utils.getProviderUri(appContext, attachment));
        }
        result.setAttachments(fileProviderAttachments);

        return result;
    }

    @VisibleForTesting
    public int getDetectorSensitivityLevel() {
        int delegateLevel = delegate.getSensitivityLevel();

        if (delegateLevel == ShakeDelegate.SENSITIVITY_LIGHT) {
            return ShakeDetector.SENSITIVITY_LIGHT;
        } else if (delegateLevel == ShakeDelegate.SENSITIVITY_HARD) {
            return ShakeDetector.SENSITIVITY_HARD;
        } else {
            return ShakeDetector.SENSITIVITY_MEDIUM;
        }
    }

    /**
     * Start shake flow manually to launch bottom sheet
     */
    public void startShakeBottomSheetFlowManually() {
        launchShakeBottomSheet(ShakyFlowCallback.SHAKY_STARTED_MANUALLY);
    }
}
